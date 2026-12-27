import 'package:flutter/material.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class CanvasToolbar extends StatelessWidget {
  final WorkflowDefinition? activeWorkflow;
  final List<WorkflowDefinition> availableWorkflows;
  final ValueChanged<WorkflowDefinition>? onSelectWorkflow;
  final VoidCallback onRun;
  final VoidCallback onStop;
  final VoidCallback onNewWorkflow;
  final bool isRunning;
  final bool canRun;

  const CanvasToolbar({
    this.activeWorkflow,
    this.availableWorkflows = const [],
    this.onSelectWorkflow,
    required this.onRun,
    required this.onStop,
    required this.onNewWorkflow,
    this.isRunning = false,
    this.canRun = true,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    return Container(
      height: 48,
      padding: const EdgeInsets.symmetric(horizontal: 16),
      decoration: BoxDecoration(
        color: colors.surface,
        border: Border(bottom: BorderSide(color: colors.line)),
      ),
      child: Row(
        children: [
          // Workflow selector / title
          if (activeWorkflow != null) ...[
            Flexible(
              child: Text(
                activeWorkflow!.name,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(
                  fontWeight: FontWeight.w600,
                  fontSize: 14,
                ),
              ),
            ),
            const SizedBox(width: 8),
          ],
          const Spacer(),
          // Actions: Load Template, New Workflow, Run / Stop
          LoomButton(
            label: 'Load Template',
            compact: true,
            variant: LoomButtonVariant.secondary,
            icon: const Icon(Icons.file_download_outlined, size: 14),
            onPressed: () {
              try {
                context.go(Routes.templates);
              } catch (_) {}
            },
          ),
          const SizedBox(width: 6),
          LoomButton(
            label: 'New Workflow',
            compact: true,
            variant: LoomButtonVariant.secondary,
            icon: const Icon(Icons.add_rounded, size: 14),
            onPressed: onNewWorkflow,
          ),
          const SizedBox(width: 6),
          if (isRunning)
            LoomButton(
              label: 'Stop',
              compact: true,
              variant: LoomButtonVariant.destructive,
              icon: const Icon(Icons.stop_rounded, size: 14),
              onPressed: onStop,
            )
          else
            LoomButton(
              label: 'Run',
              compact: true,
              variant: LoomButtonVariant.primary,
              icon: const Icon(Icons.play_arrow_rounded, size: 14),
              onPressed: canRun ? onRun : null,
            ),
        ],
      ),
    );
  }
}
