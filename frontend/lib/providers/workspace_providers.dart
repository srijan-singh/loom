import 'package:dio/dio.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/agent_execution.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/models/workspace.dart';
import 'package:loom_ui/models/workspace_knowledge.dart';
import 'package:loom_ui/providers/canvas_providers.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/api_client.dart';

final workspacesProvider = FutureProvider.autoDispose<List<Workspace>>((
  ref,
) async {
  final raw =
      await ref.watch(apiClientProvider).get('/workspaces') as List<dynamic>;
  return raw.map((j) => Workspace.fromJson(j as Map<String, dynamic>)).toList();
});

final workspaceProvider = FutureProvider.autoDispose.family<Workspace, String>((
  ref,
  id,
) async {
  final raw = await ref.watch(apiClientProvider).get('/workspaces/$id');
  return Workspace.fromJson(raw as Map<String, dynamic>);
});

/// Sessions of a workspace, newest first.
final workspaceSessionsProvider = FutureProvider.autoDispose
    .family<List<Session>, String>((ref, workspaceId) async {
      final sub = ref.watch(sseServiceProvider).events.listen((event) {
        if (event.type == WorkflowEventType.sessionStarted ||
            event.type == WorkflowEventType.sessionCompleted ||
            event.type == WorkflowEventType.sessionFailed) {
          ref.invalidateSelf();
        }
      });
      ref.onDispose(sub.cancel);
      final raw =
          await ref
                  .watch(apiClientProvider)
                  .get(
                    '/sessions',
                    queryParameters: {
                      'workspaceId': workspaceId,
                      'sort': 'recent',
                    },
                  )
              as List<dynamic>;
      return raw
          .map((j) => Session.fromJson(j as Map<String, dynamic>))
          .toList();
    });

/// Sessions of every workspace, newest first.
final allSessionsProvider = FutureProvider.autoDispose<List<Session>>((
  ref,
) async {
  final sub = ref.watch(sseServiceProvider).events.listen((event) {
    if (event.type == WorkflowEventType.sessionStarted ||
        event.type == WorkflowEventType.sessionCompleted ||
        event.type == WorkflowEventType.sessionFailed) {
      ref.invalidateSelf();
    }
  });
  ref.onDispose(sub.cancel);
  final raw =
      await ref
              .watch(apiClientProvider)
              .get('/sessions', queryParameters: {'sort': 'recent'})
          as List<dynamic>;
  return raw.map((j) => Session.fromJson(j as Map<String, dynamic>)).toList();
});

/// Every workflow, for naming the groups of sessions.
final allWorkflowsProvider =
    FutureProvider.autoDispose<List<WorkflowDefinition>>((ref) async {
      final raw =
          await ref.watch(apiClientProvider).get('/workflows') as List<dynamic>;
      return raw
          .map((j) => WorkflowDefinition.fromJson(j as Map<String, dynamic>))
          .toList();
    });

/// The sessions that ran one workflow, newest first. [workflowId] is null for
/// sessions whose workflow was deleted before sessions went with it (D-017).
class WorkflowSessions {
  final String? workflowId;
  final List<Session> sessions;

  const WorkflowSessions(this.workflowId, this.sessions);
}

/// [sessions] grouped by workflow, the workflow that ran last first.
List<WorkflowSessions> groupByWorkflow(List<Session> sessions) {
  final byWorkflow = <String?, List<Session>>{};
  for (final s in sessions) {
    (byWorkflow[s.workflowDefinitionId] ??= []).add(s);
  }
  int newest(WorkflowSessions g) => g.sessions.first.startedAt;
  return [
    for (final e in byWorkflow.entries)
      WorkflowSessions(
        e.key,
        e.value..sort((a, b) => b.startedAt.compareTo(a.startedAt)),
      ),
  ]..sort((a, b) => newest(b).compareTo(newest(a)));
}

/// A workflow cannot be deleted while one of its sessions runs.
class WorkflowRunning implements Exception {
  @override
  String toString() => 'one of its sessions is still running';
}

/// The user declined to throw away git work that was never merged, so nothing
/// was deleted.
class UnmergedWork implements Exception {
  @override
  String toString() => 'its git work is not merged, so nothing was deleted';
}

/// DELETEs [path]. The engine answers 409 `unmerged` (with the `branches`) when
/// deleting would lose git work that was never merged; then [confirmDiscard]
/// decides, and a yes retries with `?discardUnmerged=true`. A no throws
/// [UnmergedWork]. Any other failure is the [DioException].
Future<Object?> deleteDiscarding(
  ApiClient api,
  String path,
  Future<bool> Function(List<String> branches) confirmDiscard,
) async {
  try {
    return await api.delete(path);
  } on DioException catch (e) {
    final body = e.response?.data;
    if (e.response?.statusCode != 409 ||
        body is! Map ||
        body['status'] != 'unmerged') {
      rethrow;
    }
    final branches = [for (final b in body['branches'] as List) b.toString()];
    if (!await confirmDiscard(branches)) throw UnmergedWork();
    return api.delete('$path?discardUnmerged=true');
  }
}

/// Deletes a workflow with its sessions and reloads the lists. Returns what to
/// tell the user. Throws [WorkflowRunning] on a 409, [UnmergedWork] when the
/// user keeps unmerged work, else the [DioException].
Future<String> deleteWorkflow(
  ProviderContainer container,
  String id,
  String name,
  Future<bool> Function(List<String> branches) confirmDiscard,
) async {
  final Object? result;
  try {
    result = await deleteDiscarding(
      container.read(apiClientProvider),
      '/workflows/$id',
      confirmDiscard,
    );
  } on DioException catch (e) {
    if (e.response?.statusCode == 409) throw WorkflowRunning();
    rethrow;
  }
  container.invalidate(allSessionsProvider);
  container.invalidate(allWorkflowsProvider);
  container.invalidate(workspaceSessionsProvider);
  container.invalidate(workspaceWorkflowsProvider);
  container.invalidate(workspaceKnowledgeProvider);
  final map = result is Map ? result : const {};
  final sessions = (map['deletedSessions'] as num?)?.toInt() ?? 0;
  final knowledge = (map['keptKnowledge'] as num?)?.toInt() ?? 0;
  final leftover = (map['leftover'] as List?)?.length ?? 0;
  final gone = sessions == 0
      ? name
      : '$name and $sessions ${sessions == 1 ? 'session' : 'sessions'}';
  return [
    'Deleted $gone.',
    if (knowledge > 0)
      '$knowledge ${knowledge == 1 ? 'report was' : 'reports were'} kept in '
          'workspace knowledge; review them in each workspace.',
    if (leftover > 0) _leftoverNote(leftover),
  ].join(' ');
}

String _leftoverNote(int n) =>
    'Git could not remove $n ${n == 1 ? 'item' : 'items'} '
    '(worktrees or branches); remove ${n == 1 ? 'it' : 'them'} by hand.';

final sessionExecutionsProvider = FutureProvider.autoDispose
    .family<List<AgentExecution>, String>((ref, sessionId) async {
      final raw =
          await ref
                  .watch(apiClientProvider)
                  .get('/sessions/$sessionId/executions')
              as List<dynamic>;
      return raw
          .map((j) => AgentExecution.fromJson(j as Map<String, dynamic>))
          .toList();
    });

final workspaceKnowledgeProvider = FutureProvider.autoDispose
    .family<List<WorkspaceKnowledge>, String>((ref, workspaceId) async {
      final sub = ref.watch(sseServiceProvider).events.listen((event) {
        if (event.type == WorkflowEventType.agentReportWritten) {
          ref.invalidateSelf();
        }
      });
      ref.onDispose(sub.cancel);
      final raw =
          await ref
                  .watch(apiClientProvider)
                  .get('/workspaces/$workspaceId/knowledge')
              as List<dynamic>;
      return raw
          .map((j) => WorkspaceKnowledge.fromJson(j as Map<String, dynamic>))
          .toList();
    });

/// Session id → N of "Session #N": the number the engine gave it, which never
/// shifts when older sessions are deleted. Sessions without one (made before
/// numbering) count from the oldest.
Map<String, int> sessionNumbers(List<Session> sessions) {
  final oldestFirst = [...sessions]
    ..sort((a, b) => a.startedAt.compareTo(b.startedAt));
  return {
    for (var i = 0; i < oldestFirst.length; i++)
      oldestFirst[i].id: oldestFirst[i].number ?? i + 1,
  };
}

/// The number the workspace's next session will get.
int nextSessionNumber(List<Session> sessions) =>
    sessionNumbers(sessions).values.fold(0, (a, b) => a > b ? a : b) + 1;

/// What to call a session: the user's name, else "Session #N" (see [sessionNumbers]).
String sessionTitle(Session s, int number) => s.name ?? 'Session #$number';

/// Session id → [sessionTitle], numbering each workspace's sessions separately.
Map<String, String> sessionTitles(List<Session> sessions) {
  final byWorkspace = <String, List<Session>>{};
  for (final s in sessions) {
    (byWorkspace[s.workspaceId] ??= []).add(s);
  }
  final titles = <String, String>{};
  for (final group in byWorkspace.values) {
    group.sort((a, b) => a.startedAt.compareTo(b.startedAt));
    for (var i = 0; i < group.length; i++) {
      final s = group[i];
      titles[s.id] = sessionTitle(s, s.number ?? i + 1);
    }
  }
  return titles;
}

/// [sessionTitle] of the session with [id] in [sessions], or "Session #N" from
/// [number] while the list does not have it yet.
String sessionTitleFor(List<Session>? sessions, String? id, int number) =>
    sessionTitles(sessions ?? const [])[id] ?? 'Session #$number';

/// Renames a session ("Session #N" again when [name] is blank) and reloads the lists.
Future<void> renameSession(
  ProviderContainer container,
  Session s,
  String name,
) async {
  await container
      .read(apiClientProvider)
      .patch('/sessions/${s.id}', data: {'name': name});
  container.invalidate(allSessionsProvider);
  container.invalidate(workspaceSessionsProvider(s.workspaceId));
}

/// Outcome of [pruneOldSessions]: [summary] when there is something to report,
/// and [failed] when the `/sessions/prune` request failed.
typedef PruneOutcome = ({String? summary, bool failed});

/// Deletes sessions past the retention setting (if any) and reloads the lists.
Future<PruneOutcome> pruneOldSessions(ProviderContainer container) async {
  final days = container
      .read(storageServiceProvider)
      .loadSessionRetentionDays();
  if (days == null) return (summary: null, failed: false);
  try {
    final result = await container.read(apiClientProvider).pruneSessions(days);
    return (summary: pruneSummary(result), failed: false);
  } on DioException {
    return (summary: null, failed: true);
  } finally {
    container.invalidate(allSessionsProvider);
    container.invalidate(workspaceSessionsProvider);
    container.invalidate(workspaceKnowledgeProvider);
  }
}

/// What a prune result means for the user; null when nothing happened.
String? pruneSummary(Map<String, dynamic> result) {
  final deleted = (result['deleted'] as num?)?.toInt() ?? 0;
  final knowledge = (result['keptKnowledge'] as num?)?.toInt() ?? 0;
  final sessions = (result['keptSessions'] as num?)?.toInt() ?? 0;
  final leftover = (result['leftover'] as List?)?.length ?? 0;
  if (deleted == 0 && sessions == 0 && leftover == 0) return null;
  return [
    if (deleted > 0)
      'Deleted $deleted old ${deleted == 1 ? 'session' : 'sessions'}.',
    if (knowledge > 0)
      '$knowledge ${knowledge == 1 ? 'report was' : 'reports were'} kept in '
          'workspace knowledge; review them in each workspace.',
    if (sessions > 0)
      '$sessions ${sessions == 1 ? 'session was' : 'sessions were'} kept '
          'because of unmerged git work.',
    if (leftover > 0) _leftoverNote(leftover),
  ].join(' ');
}

/// Agent id → name, empty until the agent library has loaded.
final agentNamesProvider = Provider.autoDispose<Map<String, String>>(
  (ref) => {
    for (final a in ref.watch(agentsProvider).value ?? <AgentDefinition>[])
      a.id: a.name,
  },
);
