import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/agent_execution.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/models/workspace.dart';
import 'package:loom_ui/models/workspace_knowledge.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/providers/permission_providers.dart';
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

/// Session id → "Session #N", where N counts the workspace's sessions from the oldest.
Map<String, int> sessionNumbers(List<Session> sessions) {
  final oldestFirst = [...sessions]
    ..sort((a, b) => a.startedAt.compareTo(b.startedAt));
  return {
    for (var i = 0; i < oldestFirst.length; i++) oldestFirst[i].id: i + 1,
  };
}

/// Agent id → name, empty until the agent library has loaded.
final agentNamesProvider = Provider.autoDispose<Map<String, String>>(
  (ref) => {
    for (final a in ref.watch(agentsProvider).value ?? <AgentDefinition>[])
      a.id: a.name,
  },
);
