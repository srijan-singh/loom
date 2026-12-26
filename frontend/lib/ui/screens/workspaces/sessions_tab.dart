import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/workspace_session_row.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class SessionsTab extends ConsumerStatefulWidget {
  final String workspaceId;

  /// Switches the workspace to its Canvas tab (live state of a running session).
  final VoidCallback onOpenCanvas;

  const SessionsTab({
    required this.workspaceId,
    required this.onOpenCanvas,
    super.key,
  });

  @override
  ConsumerState<SessionsTab> createState() => _SessionsTabState();
}

class _SessionsTabState extends ConsumerState<SessionsTab>
    with AutomaticKeepAliveClientMixin {
  @override
  bool get wantKeepAlive => true;

  @override
  Widget build(BuildContext context) {
    super.build(context);
    final colors = LoomColors.of(context);
    final sessionsAsync = ref.watch(
      workspaceSessionsProvider(widget.workspaceId),
    );

    return sessionsAsync.when(
      loading: () => const Center(child: CircularProgressIndicator()),
      error: (_, _) => Padding(
        padding: const EdgeInsets.all(28),
        child: EmptyState(
          icon: Icons.error_outline_rounded,
          headline: 'Could not load sessions',
          body: 'Make sure the Loom engine is running.',
          actionLabel: 'Retry',
          onAction: () =>
              ref.invalidate(workspaceSessionsProvider(widget.workspaceId)),
          colors: colors,
        ),
      ),
      data: (sessions) {
        if (sessions.isEmpty) {
          return Padding(
            padding: const EdgeInsets.all(28),
            child: EmptyState(
              icon: Icons.history_rounded,
              headline: 'No sessions yet',
              body: 'Run a workflow to see its history here.',
              colors: colors,
            ),
          );
        }
        final numbers = sessionNumbers(sessions);
        return ListView(
          key: PageStorageKey('sessions-${widget.workspaceId}'),
          padding: const EdgeInsets.fromLTRB(28, 16, 28, 28),
          children: [
            for (final s in sessions)
              WorkspaceSessionRow(
                key: ValueKey(s.id),
                session: s,
                number: numbers[s.id]!,
                onOpenCanvas: widget.onOpenCanvas,
              ),
          ],
        );
      },
    );
  }
}
