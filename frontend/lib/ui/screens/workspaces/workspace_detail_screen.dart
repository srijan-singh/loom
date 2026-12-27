import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/confirm_dialog.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/components/loom_text_field.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas_tab.dart';
import 'package:loom_ui/ui/screens/workspaces/knowledge_tab.dart';
import 'package:loom_ui/ui/screens/workspaces/sessions_tab.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

enum _MenuAction { rename, delete }

/// Workspace detail shell: header, [ Canvas | Sessions | Knowledge ] tabs.
/// The workspace comes from [workspaceProvider]; each tab takes the workspace id.
class WorkspaceDetailScreen extends ConsumerStatefulWidget {
  final String workspaceId;

  /// Tab shown first: 0 Canvas, 1 Sessions, 2 Knowledge.
  final int initialTab;

  const WorkspaceDetailScreen({
    required this.workspaceId,
    this.initialTab = 0,
    super.key,
  });

  @override
  ConsumerState<WorkspaceDetailScreen> createState() =>
      _WorkspaceDetailScreenState();
}

class _WorkspaceDetailScreenState extends ConsumerState<WorkspaceDetailScreen>
    with SingleTickerProviderStateMixin {
  static const _canvasTab = 0;

  late final TabController _tabs = TabController(
    length: 3,
    vsync: this,
    initialIndex: widget.initialTab,
  );

  @override
  void dispose() {
    _tabs.dispose();
    super.dispose();
  }

  Future<void> _rename(String currentName) async {
    final name = await showDialog<String>(
      context: context,
      builder: (_) => _RenameDialog(initial: currentName),
    );
    if (name == null || name == currentName || !mounted) return;
    final container = ProviderScope.containerOf(context, listen: false);
    final workspaceId = widget.workspaceId;
    try {
      await container
          .read(apiClientProvider)
          .put('/workspaces/$workspaceId', data: {'name': name});
      container.invalidate(workspaceProvider(workspaceId));
      container.invalidate(workspacesProvider);
    } on DioException {
      if (mounted) _toast('Could not rename the workspace.');
    }
  }

  Future<void> _delete(String name) async {
    final confirmed = await ConfirmDialog.show(
      context,
      title: 'Delete "$name"?',
      message:
          'Its sessions and knowledge are deleted too. This cannot be undone.',
      confirmLabel: 'Delete',
      isDestructive: true,
    );
    if (!confirmed || !mounted) return;
    final container = ProviderScope.containerOf(context, listen: false);
    final workspaceId = widget.workspaceId;
    try {
      await container
          .read(apiClientProvider)
          .delete('/workspaces/$workspaceId');
      container.invalidate(workspacesProvider);
      if (mounted) context.go(Routes.workspaces);
    } on DioException catch (e) {
      if (mounted) {
        _toast(
          e.response?.statusCode == 409
              ? 'A session is still running in this workspace.'
              : 'Could not delete the workspace.',
        );
      }
    }
  }

  void _toast(String message) =>
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(message)));

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final workspaceAsync = ref.watch(workspaceProvider(widget.workspaceId));
    final name = workspaceAsync.value?.name;

    return Scaffold(
      backgroundColor: colors.bg,
      body: Column(
        children: [
          Container(
            height: 52,
            padding: const EdgeInsets.symmetric(horizontal: 16),
            color: colors.surface,
            child: Row(
              children: [
                TextButton.icon(
                  onPressed: () => context.go(Routes.workspaces),
                  icon: const Icon(Icons.arrow_back_rounded, size: 18),
                  label: const Text('Workspaces'),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    name ?? '',
                    overflow: TextOverflow.ellipsis,
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                ),
                if (name != null)
                  PopupMenuButton<_MenuAction>(
                    tooltip: 'More',
                    icon: Icon(Icons.more_vert_rounded, color: colors.ink2),
                    onSelected: (a) => switch (a) {
                      _MenuAction.rename => _rename(name),
                      _MenuAction.delete => _delete(name),
                    },
                    itemBuilder: (_) => const [
                      PopupMenuItem(
                        value: _MenuAction.rename,
                        child: Text('Rename'),
                      ),
                      PopupMenuItem(
                        value: _MenuAction.delete,
                        child: Text('Delete'),
                      ),
                    ],
                  ),
              ],
            ),
          ),
          Container(
            color: colors.surface,
            alignment: Alignment.centerLeft,
            child: TabBar(
              controller: _tabs,
              isScrollable: true,
              tabAlignment: TabAlignment.start,
              labelColor: colors.accentInk,
              unselectedLabelColor: colors.ink3,
              indicatorColor: colors.accent,
              dividerColor: colors.line,
              tabs: const [
                Tab(text: 'Canvas'),
                Tab(text: 'Sessions'),
                Tab(text: 'Knowledge'),
              ],
            ),
          ),
          Expanded(
            child: workspaceAsync.when(
              loading: () => const Center(child: CircularProgressIndicator()),
              error: (_, _) => Padding(
                padding: const EdgeInsets.all(28),
                child: EmptyState(
                  icon: Icons.error_outline_rounded,
                  headline: 'Could not load this workspace',
                  body:
                      'It may have been deleted, or the engine is not running.',
                  actionLabel: 'Retry',
                  onAction: () =>
                      ref.invalidate(workspaceProvider(widget.workspaceId)),
                  colors: colors,
                ),
              ),
              data: (_) => TabBarView(
                controller: _tabs,
                children: [
                  CanvasTab(workspaceId: widget.workspaceId),
                  SessionsTab(
                    workspaceId: widget.workspaceId,
                    onOpenCanvas: () => _tabs.animateTo(_canvasTab),
                  ),
                  KnowledgeTab(workspaceId: widget.workspaceId),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _RenameDialog extends StatefulWidget {
  final String initial;
  const _RenameDialog({required this.initial});

  @override
  State<_RenameDialog> createState() => _RenameDialogState();
}

class _RenameDialogState extends State<_RenameDialog> {
  late final _name = TextEditingController(text: widget.initial);

  @override
  void dispose() {
    _name.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final valid = _name.text.trim().isNotEmpty;

    return Dialog(
      backgroundColor: colors.surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(LoomRadius.window),
        side: BorderSide(color: colors.line),
      ),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 420),
        child: Padding(
          padding: const EdgeInsets.all(LoomSpace.s24),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                'Rename workspace',
                style: TextStyle(
                  fontSize: 16,
                  fontWeight: FontWeight.w600,
                  color: colors.ink,
                ),
              ),
              const SizedBox(height: LoomSpace.s16),
              LoomTextField(
                label: 'Name',
                controller: _name,
                onChanged: (_) => setState(() {}),
              ),
              const SizedBox(height: LoomSpace.s24),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  LoomButton(
                    label: 'Cancel',
                    variant: LoomButtonVariant.secondary,
                    compact: true,
                    onPressed: () => Navigator.of(context).pop(),
                  ),
                  const SizedBox(width: LoomSpace.s8),
                  LoomButton(
                    label: 'Rename',
                    compact: true,
                    onPressed: valid
                        ? () => Navigator.of(context).pop(_name.text.trim())
                        : null,
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}
