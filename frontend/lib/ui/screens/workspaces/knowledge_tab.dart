import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/workspace_knowledge.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/confirm_dialog.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/knowledge_card.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// "AgentName · Session #N" (or the session's name; "(deleted)" after it is
/// pruned), or whichever part is known; null when none is.
String? knowledgeByline(
  WorkspaceKnowledge entry,
  Map<String, String> agentNames,
  Map<String, String> sessionTitles,
) {
  final agent = agentNames[entry.agentDefinitionId];
  final removed = entry.removedSession;
  final parts = [
    ?agent,
    ?sessionTitles[entry.sessionId],
    if (removed != null) '$removed (deleted)',
  ];
  return parts.isEmpty ? null : parts.join(' · ');
}

class KnowledgeTab extends ConsumerStatefulWidget {
  final String workspaceId;

  const KnowledgeTab({required this.workspaceId, super.key});

  @override
  ConsumerState<KnowledgeTab> createState() => _KnowledgeTabState();
}

class _KnowledgeTabState extends ConsumerState<KnowledgeTab>
    with AutomaticKeepAliveClientMixin {
  String _query = '';

  @override
  bool get wantKeepAlive => true;

  /// Deletes the reports whose session was deleted, after confirmation.
  Future<void> _deleteOrphans(List<WorkspaceKnowledge> entries) async {
    final orphans = entries.where((e) => e.removedSession != null).toList();
    final confirmed = await ConfirmDialog.show(
      context,
      title: 'Delete ${orphans.length} reports?',
      message:
          'These reports came from sessions that were deleted. This cannot be undone.',
      confirmLabel: 'Delete',
      isDestructive: true,
    );
    if (!confirmed || !mounted) return;
    final container = ProviderScope.containerOf(context, listen: false);
    final messenger = ScaffoldMessenger.of(context);
    try {
      for (final e in orphans) {
        await container
            .read(apiClientProvider)
            .delete('/workspaces/${widget.workspaceId}/knowledge/${e.id}');
      }
    } on DioException {
      messenger.showSnackBar(
        const SnackBar(content: Text('Could not delete every report.')),
      );
    }
    container.invalidate(workspaceKnowledgeProvider(widget.workspaceId));
  }

  @override
  Widget build(BuildContext context) {
    super.build(context);
    final colors = LoomColors.of(context);
    final knowledgeAsync = ref.watch(
      workspaceKnowledgeProvider(widget.workspaceId),
    );
    final agentNames = ref.watch(agentNamesProvider);
    final titles = sessionTitles(
      ref.watch(workspaceSessionsProvider(widget.workspaceId)).value ??
          const [],
    );

    return Padding(
      padding: const EdgeInsets.fromLTRB(28, 20, 28, 0),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'Workspace knowledge store',
            style: Theme.of(context).textTheme.titleMedium,
          ),
          Text(
            'Reports written by agents in this workspace',
            style: TextStyle(fontSize: 13, color: colors.ink2),
          ),
          const SizedBox(height: 12),
          TextField(
            onChanged: (v) => setState(() => _query = v.trim().toLowerCase()),
            style: TextStyle(color: colors.ink, fontSize: 14),
            decoration: InputDecoration(
              hintText: 'Search reports',
              hintStyle: TextStyle(color: colors.ink3, fontSize: 14),
              prefixIcon: Icon(
                Icons.search_rounded,
                size: 18,
                color: colors.ink3,
              ),
              filled: true,
              fillColor: colors.surface,
              isDense: true,
              enabledBorder: OutlineInputBorder(
                borderSide: BorderSide(color: colors.lineStrong),
                borderRadius: BorderRadius.circular(LoomRadius.control),
              ),
              focusedBorder: OutlineInputBorder(
                borderSide: BorderSide(color: colors.accent, width: 1.5),
                borderRadius: BorderRadius.circular(LoomRadius.control),
              ),
            ),
          ),
          const SizedBox(height: 12),
          Expanded(
            child: knowledgeAsync.when(
              loading: () => const Center(child: CircularProgressIndicator()),
              error: (_, _) => EmptyState(
                icon: Icons.error_outline_rounded,
                headline: 'Could not load knowledge',
                body: 'Make sure the Loom engine is running.',
                actionLabel: 'Retry',
                onAction: () => ref.invalidate(
                  workspaceKnowledgeProvider(widget.workspaceId),
                ),
                colors: colors,
              ),
              data: (entries) {
                if (entries.isEmpty) {
                  return EmptyState(
                    icon: Icons.menu_book_rounded,
                    headline: 'No reports yet',
                    body: 'Run a workflow to generate knowledge.',
                    colors: colors,
                  );
                }
                final shown = entries
                    .where(
                      (e) =>
                          e.title.toLowerCase().contains(_query) ||
                          e.content.toLowerCase().contains(_query),
                    )
                    .toList();
                if (shown.isEmpty) {
                  return Padding(
                    padding: const EdgeInsets.only(top: 12),
                    child: Text(
                      'No reports match "$_query".',
                      style: TextStyle(fontSize: 13.5, color: colors.ink2),
                    ),
                  );
                }
                return ListView(
                  key: PageStorageKey('knowledge-${widget.workspaceId}'),
                  padding: const EdgeInsets.only(bottom: 28),
                  children: [
                    if (entries.any((e) => e.removedSession != null))
                      _DeletedSessionsNotice(
                        count: entries
                            .where((e) => e.removedSession != null)
                            .length,
                        onDelete: () => _deleteOrphans(entries),
                      ),
                    for (final e in shown)
                      KnowledgeCard(
                        entry: e,
                        byline: knowledgeByline(e, agentNames, titles),
                        onTap: () => context.push(
                          '${Routes.workspaces}/${widget.workspaceId}'
                          '/knowledge/${e.id}',
                        ),
                      ),
                  ],
                );
              },
            ),
          ),
        ],
      ),
    );
  }
}

/// Tells the user that some reports outlived their session, and offers to delete them.
class _DeletedSessionsNotice extends StatelessWidget {
  final int count;
  final VoidCallback onDelete;

  const _DeletedSessionsNotice({required this.count, required this.onDelete});

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    return Container(
      key: const ValueKey('knowledge-deleted-sessions'),
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: colors.sunken,
        borderRadius: BorderRadius.circular(LoomRadius.control),
        border: Border.all(color: colors.line),
      ),
      child: Row(
        children: [
          Expanded(
            child: Text(
              '$count ${count == 1 ? 'report comes' : 'reports come'} from '
              'sessions that were deleted. They are kept and agents still read '
              'them.',
              style: TextStyle(fontSize: 13, color: colors.ink2),
            ),
          ),
          const SizedBox(width: 12),
          LoomButton(
            label: 'Delete them',
            variant: LoomButtonVariant.secondary,
            compact: true,
            onPressed: onDelete,
          ),
        ],
      ),
    );
  }
}
