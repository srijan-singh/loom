import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/ui/components/confirm_dialog.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/rename_dialog.dart';
import 'package:loom_ui/ui/components/session_row.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Rows for [shown]. [all] is every session, so numbering matches the full history.
class SessionRows extends ConsumerWidget {
  final List<Session> shown;
  final List<Session> all;
  final Map<String, String>? titles;

  const SessionRows({
    required this.shown,
    required this.all,
    this.titles,
    super.key,
  });

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    if (shown.isEmpty) return const SizedBox.shrink();
    final resolvedTitles = titles ?? sessionTitles(all);
    final workspaces = {
      for (final w in ref.watch(workspacesProvider).value ?? const [])
        w.id: w.name,
    };
    return Column(
      children: [
        for (final s in shown)
          SessionRow(
            key: ValueKey(s.id),
            session: s,
            title: resolvedTitles[s.id]!,
            workspaceName: workspaces[s.workspaceId],
            onTap: () => context.go(
              '${Routes.workspaces}/${s.workspaceId}?tab=sessions',
            ),
            onRename: () =>
                promptRenameSession(context, s, resolvedTitles[s.id]!),
          ),
      ],
    );
  }
}

/// Sessions grouped under the workflow that ran them, the workflow run last
/// first. [maxWorkflows] and [maxSessions] cut the list short (null: show all).
class WorkflowGroups extends ConsumerWidget {
  final List<Session> sessions;
  final int? maxWorkflows;
  final int? maxSessions;

  const WorkflowGroups({
    required this.sessions,
    this.maxWorkflows,
    this.maxSessions,
    super.key,
  });

  static String _name(WorkflowSessions g, Map<String, String> names) =>
      g.workflowId == null
      ? 'Deleted workflow'
      : names[g.workflowId] ?? 'Workflow';

  Future<void> _delete(
    BuildContext context,
    WorkflowSessions group,
    String name,
  ) async {
    final confirmed = await ConfirmDialog.show(
      context,
      title: 'Delete $name?',
      message:
          'Deletes the workflow and its ${group.sessions.length} '
          '${group.sessions.length == 1 ? 'session' : 'sessions'}, with their '
          'git branches and worktrees. This cannot be undone.',
      confirmLabel: 'Delete',
      isDestructive: true,
    );
    if (!confirmed || !context.mounted) return;
    final container = ProviderScope.containerOf(context, listen: false);
    final messenger = ScaffoldMessenger.of(context);
    String message;
    try {
      message = await deleteWorkflow(
        container,
        group.workflowId!,
        name,
        (branches) async =>
            context.mounted &&
            await ConfirmDialog.discardUnmerged(context, branches),
      );
    } on WorkflowRunning {
      message = 'Could not delete $name: one of its sessions is still running.';
    } on UnmergedWork {
      message = '$name was kept: its git work is not merged.';
    } on DioException {
      message = 'Could not delete $name.';
    }
    messenger.showSnackBar(SnackBar(content: Text(message)));
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final colors = LoomColors.of(context);
    final names = <String, String>{
      for (final w
          in ref.watch(allWorkflowsProvider).value ??
              const <WorkflowDefinition>[])
        w.id: w.name,
    };
    final groups = groupByWorkflow(
      sessions,
    ).take(maxWorkflows ?? sessions.length);
    final titles = maxSessions == 0 ? null : sessionTitles(sessions);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        for (final g in groups) ...[
          Padding(
            padding: const EdgeInsets.only(top: 12),
            child: Row(
              children: [
                Expanded(
                  child: InkWell(
                    onTap: () {
                      final wsId = g.sessions.first.workspaceId;
                      final target = g.workflowId == null
                          ? '${Routes.workspaces}/$wsId?tab=sessions'
                          : '${Routes.workspaces}/$wsId'
                                '?workflowId=${Uri.encodeComponent(g.workflowId!)}';
                      context.go(target);
                    },
                    child: Text(
                      '${_name(g, names)} · ${g.sessions.length} '
                      '${g.sessions.length == 1 ? 'session' : 'sessions'}',
                      style: TextStyle(
                        fontSize: 13,
                        fontWeight: FontWeight.w600,
                        color: colors.ink2,
                      ),
                    ),
                  ),
                ),
                if (g.workflowId != null)
                  IconButton(
                    tooltip: 'Delete workflow',
                    iconSize: 16,
                    visualDensity: VisualDensity.compact,
                    icon: Icon(Icons.delete_outline, color: colors.ink3),
                    onPressed: () => _delete(context, g, _name(g, names)),
                  ),
              ],
            ),
          ),
          if (maxSessions != 0)
            SessionRows(
              shown: g.sessions.take(maxSessions ?? g.sessions.length).toList(),
              all: sessions,
              titles: titles,
            ),
        ],
      ],
    );
  }
}

/// Every workflow that has been run, across all workspaces, with its sessions.
class SessionsScreen extends ConsumerWidget {
  const SessionsScreen({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final colors = LoomColors.of(context);
    final sessionsAsync = ref.watch(allSessionsProvider);

    return Scaffold(
      backgroundColor: colors.bg,
      body: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(28, 24, 28, 40),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text('Workflows', style: Theme.of(context).textTheme.titleLarge),
            const SizedBox(height: 16),
            sessionsAsync.when(
              loading: () => const Center(child: CircularProgressIndicator()),
              error: (_, _) => EmptyState(
                icon: Icons.error_outline_rounded,
                headline: 'Could not load workflows',
                body: 'Make sure the Loom engine is running.',
                actionLabel: 'Retry',
                onAction: () => ref.invalidate(allSessionsProvider),
                colors: colors,
              ),
              data: (sessions) => sessions.isEmpty
                  ? EmptyState(
                      icon: Icons.history_rounded,
                      headline: 'No workflows run yet',
                      body: 'Workflows appear here once you run one.',
                      colors: colors,
                    )
                  : WorkflowGroups(sessions: sessions),
            ),
          ],
        ),
      ),
    );
  }
}
