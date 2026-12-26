import 'package:flutter/material.dart';
import 'package:loom_ui/models/agent_execution.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';
import 'package:loom_ui/utils/format.dart';

/// One agent inside a session's detail panel: status icon, name, duration.
class AgentExecutionRow extends StatelessWidget {
  final String agentName;
  final AgentExecution execution;

  const AgentExecutionRow({
    required this.agentName,
    required this.execution,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final (icon, color) = switch (execution.status) {
      AgentExecutionStatus.completed => (
        Icons.check_circle_rounded,
        colors.success,
      ),
      AgentExecutionStatus.failed => (Icons.error_rounded, colors.danger),
      AgentExecutionStatus.running => (
        Icons.play_circle_rounded,
        colors.accent,
      ),
      AgentExecutionStatus.pending => (Icons.schedule_rounded, colors.ink3),
    };
    final end = execution.completedAt;

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        children: [
          Icon(icon, size: 16, color: color),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              agentName,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(fontSize: 13.5, color: colors.ink),
            ),
          ),
          Text(
            end == null || execution.startedAt <= 0
                ? '—'
                : formatDuration(end - execution.startedAt),
            style: TextStyle(fontSize: 12.5, color: colors.ink3),
          ),
        ],
      ),
    );
  }
}
