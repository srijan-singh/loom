import 'package:flutter/material.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class CanvasToolbar extends StatelessWidget {
  final WorkflowDefinition? activeWorkflow;
  final List<WorkflowDefinition> availableWorkflows;
  final ValueChanged<WorkflowDefinition>? onSelectWorkflow;
  final VoidCallback onRun;
  final VoidCallback onStop;
  final VoidCallback onNewWorkflow;
  final VoidCallback? onLoadTemplate;
  final VoidCallback? onRenameWorkflow;
  final VoidCallback? onDeleteWorkflow;
  final VoidCallback? onDuplicateWorkflow;
  final bool isRunning;
  final bool canRun;

  /// False while a run starts or executes: workflow-changing actions are off.
  final bool canChangeWorkflow;

  const CanvasToolbar({
    this.activeWorkflow,
    this.availableWorkflows = const [],
    this.onSelectWorkflow,
    required this.onRun,
    required this.onStop,
    required this.onNewWorkflow,
    this.onLoadTemplate,
    this.onRenameWorkflow,
    this.onDeleteWorkflow,
    this.onDuplicateWorkflow,
    this.isRunning = false,
    this.canRun = true,
    this.canChangeWorkflow = true,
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
              child: availableWorkflows.length > 1
                  ? DropdownButton<String>(
                      value:
                          availableWorkflows.any(
                            (w) => w.id == activeWorkflow!.id,
                          )
                          ? activeWorkflow!.id
                          : null,
                      hint: Text(activeWorkflow!.name),
                      isExpanded: true,
                      underline: const SizedBox.shrink(),
                      style: TextStyle(
                        fontWeight: FontWeight.w600,
                        fontSize: 14,
                        color: colors.ink,
                      ),
                      items: [
                        for (final w in availableWorkflows)
                          DropdownMenuItem(
                            value: w.id,
                            child: Text(
                              w.name,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                      ],
                      onChanged: canChangeWorkflow && onSelectWorkflow != null
                          ? (id) => onSelectWorkflow!(
                              availableWorkflows.firstWhere((w) => w.id == id),
                            )
                          : null,
                    )
                  : Text(
                      activeWorkflow!.name,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontWeight: FontWeight.w600,
                        fontSize: 14,
                      ),
                    ),
            ),
            if (onRenameWorkflow != null &&
                onDuplicateWorkflow != null &&
                onDeleteWorkflow != null)
              PopupMenuButton<String>(
                tooltip: 'Workflow',
                enabled: canChangeWorkflow,
                onSelected: (action) => switch (action) {
                  'rename' => onRenameWorkflow!(),
                  'duplicate' => onDuplicateWorkflow!(),
                  _ => onDeleteWorkflow!(),
                },
                itemBuilder: (_) => const [
                  PopupMenuItem(
                    value: 'rename',
                    child: Text('Rename workflow'),
                  ),
                  PopupMenuItem(
                    value: 'duplicate',
                    child: Text('Duplicate workflow'),
                  ),
                  PopupMenuItem(
                    value: 'delete',
                    child: Text('Delete workflow'),
                  ),
                ],
              ),
            const SizedBox(width: 8),
          ],
          const Spacer(),
          // Actions: Load Template, New Workflow, Run / Stop
          if (onLoadTemplate != null) ...[
            LoomButton(
              label: 'Load Template',
              compact: true,
              variant: LoomButtonVariant.secondary,
              icon: const Icon(Icons.view_quilt_outlined, size: 14),
              onPressed: canChangeWorkflow ? onLoadTemplate : null,
            ),
            const SizedBox(width: 6),
          ],
          LoomButton(
            label: 'New Workflow',
            compact: true,
            variant: LoomButtonVariant.secondary,
            icon: const Icon(Icons.add_rounded, size: 14),
            onPressed: canChangeWorkflow ? onNewWorkflow : null,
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
