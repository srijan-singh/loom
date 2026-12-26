import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/components/new_workspace_dialog.dart';
import 'package:loom_ui/ui/components/workspace_card.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class WorkspacesScreen extends ConsumerStatefulWidget {
  /// Opens the "new workspace" dialog as soon as the screen is shown.
  final bool openNewDialog;

  const WorkspacesScreen({this.openNewDialog = false, super.key});

  @override
  ConsumerState<WorkspacesScreen> createState() => _WorkspacesScreenState();
}

class _WorkspacesScreenState extends ConsumerState<WorkspacesScreen> {
  @override
  void initState() {
    super.initState();
    if (widget.openNewDialog) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _createWorkspace();
      });
    }
  }

  Future<void> _createWorkspace() async {
    final created = await NewWorkspaceDialog.show(context);
    if (!mounted) return;
    if (created == null) {
      // Opened from /workspaces/new: don't leave that URL behind.
      if (widget.openNewDialog) context.go(Routes.workspaces);
      return;
    }
    ref.invalidate(workspacesProvider);
    context.go('${Routes.workspaces}/${created.id}');
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final workspacesAsync = ref.watch(workspacesProvider);

    return Scaffold(
      backgroundColor: colors.bg,
      body: Padding(
        padding: const EdgeInsets.fromLTRB(28, 24, 28, 0),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Text(
                  'Workspaces',
                  style: Theme.of(context).textTheme.titleLarge,
                ),
                const Spacer(),
                LoomButton(
                  label: '+ New Workspace',
                  onPressed: _createWorkspace,
                ),
              ],
            ),
            const SizedBox(height: 20),
            Expanded(
              child: workspacesAsync.when(
                loading: () => const Center(child: CircularProgressIndicator()),
                error: (_, _) => EmptyState(
                  icon: Icons.error_outline_rounded,
                  headline: 'Could not load workspaces',
                  body: 'Make sure the Loom engine is running.',
                  actionLabel: 'Retry',
                  onAction: () => ref.invalidate(workspacesProvider),
                  colors: colors,
                ),
                data: (workspaces) => workspaces.isEmpty
                    ? EmptyState(
                        icon: Icons.workspaces_rounded,
                        headline: 'No workspaces yet',
                        body: 'Create one to get started.',
                        colors: colors,
                      )
                    : ListView(
                        children: [
                          for (final w in workspaces)
                            WorkspaceCard(
                              workspace: w,
                              onTap: () =>
                                  context.go('${Routes.workspaces}/${w.id}'),
                            ),
                        ],
                      ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
