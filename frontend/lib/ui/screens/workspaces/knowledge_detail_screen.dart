import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/markdown_preview.dart';
import 'package:loom_ui/ui/screens/workspaces/knowledge_tab.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';
import 'package:loom_ui/utils/format.dart';

class KnowledgeDetailScreen extends ConsumerWidget {
  final String workspaceId;
  final String knowledgeId;

  const KnowledgeDetailScreen({
    required this.workspaceId,
    required this.knowledgeId,
    super.key,
  });

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final colors = LoomColors.of(context);
    final knowledgeAsync = ref.watch(workspaceKnowledgeProvider(workspaceId));
    final entry = knowledgeAsync.value
        ?.where((k) => k.id == knowledgeId)
        .firstOrNull;
    final agentNames = ref.watch(agentNamesProvider);
    final numbers = sessionNumbers(
      ref.watch(workspaceSessionsProvider(workspaceId)).value ?? const [],
    );

    return Scaffold(
      backgroundColor: colors.bg,
      body: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Container(
            height: 52,
            padding: const EdgeInsets.symmetric(horizontal: 16),
            decoration: BoxDecoration(
              color: colors.surface,
              border: Border(bottom: BorderSide(color: colors.line)),
            ),
            child: Row(
              children: [
                TextButton.icon(
                  onPressed: () => context.canPop()
                      ? context.pop()
                      : context.go(
                          '${Routes.workspaces}/$workspaceId?tab=knowledge',
                        ),
                  icon: const Icon(Icons.arrow_back_rounded, size: 18),
                  label: const Text('Knowledge'),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    entry?.title ?? '',
                    overflow: TextOverflow.ellipsis,
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                ),
              ],
            ),
          ),
          Expanded(
            child: knowledgeAsync.isLoading && entry == null
                ? const Center(child: CircularProgressIndicator())
                : knowledgeAsync.hasError && entry == null
                ? Padding(
                    padding: const EdgeInsets.all(28),
                    child: EmptyState(
                      icon: Icons.error_outline_rounded,
                      headline: 'Could not load knowledge',
                      body: 'Make sure the Loom engine is running.',
                      actionLabel: 'Retry',
                      onAction: () => ref.invalidate(
                        workspaceKnowledgeProvider(workspaceId),
                      ),
                      colors: colors,
                    ),
                  )
                : entry == null
                ? Padding(
                    padding: const EdgeInsets.all(28),
                    child: EmptyState(
                      icon: Icons.menu_book_rounded,
                      headline: 'Report not found',
                      body: 'It may have been removed.',
                      colors: colors,
                    ),
                  )
                : SingleChildScrollView(
                    padding: const EdgeInsets.all(28),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        MarkdownPreview(data: entry.content),
                        const SizedBox(height: 24),
                        Divider(color: colors.line),
                        Text(
                          [
                            ?knowledgeByline(entry, agentNames, numbers),
                            formatTimestamp(entry.createdAt),
                          ].join(' · '),
                          style: TextStyle(fontSize: 12.5, color: colors.ink3),
                        ),
                      ],
                    ),
                  ),
          ),
        ],
      ),
    );
  }
}
