import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/agent_execution.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/ui/components/agent_execution_row.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/components/output_modal.dart';
import 'package:loom_ui/ui/components/rename_dialog.dart';
import 'package:loom_ui/ui/components/report_modal.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';
import 'package:loom_ui/utils/format.dart';

/// Session list item for a workspace. Finished sessions get a [→] that expands
/// an inline detail panel; a running session has a pulsing dot, no [→], and
/// calls [onOpenCanvas] when tapped.
///
/// (Not the dashboard's `SessionRow`, which is a flat list entry.)
class WorkspaceSessionRow extends ConsumerStatefulWidget {
  final Session session;
  final String title;
  final VoidCallback onOpenCanvas;

  const WorkspaceSessionRow({
    required this.session,
    required this.title,
    required this.onOpenCanvas,
    super.key,
  });

  @override
  ConsumerState<WorkspaceSessionRow> createState() =>
      _WorkspaceSessionRowState();
}

class _WorkspaceSessionRowState extends ConsumerState<WorkspaceSessionRow> {
  bool _expanded = false;

  bool get _running => widget.session.status == SessionStatus.running;
  bool get _expandable =>
      widget.session.status != SessionStatus.running &&
      widget.session.status != SessionStatus.created;

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final s = widget.session;

    return Container(
      decoration: BoxDecoration(
        border: Border(top: BorderSide(color: colors.line)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          InkWell(
            onTap: _running ? widget.onOpenCanvas : null,
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 10, horizontal: 8),
              child: Row(
                children: [
                  _StatusDot(status: s.status, colors: colors),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Text(
                      widget.title,
                      style: TextStyle(
                        fontSize: 14,
                        fontWeight: FontWeight.w500,
                        color: colors.ink,
                      ),
                    ),
                  ),
                  IconButton(
                    tooltip: 'Rename',
                    iconSize: 16,
                    visualDensity: VisualDensity.compact,
                    icon: Icon(Icons.edit_outlined, color: colors.ink3),
                    onPressed: () =>
                        promptRenameSession(context, s, widget.title),
                  ),
                  Text(
                    relativeTime(s.startedAt),
                    style: TextStyle(fontSize: 12.5, color: colors.ink3),
                  ),
                  SizedBox(
                    width: 36,
                    child: _expandable
                        ? IconButton(
                            tooltip: _expanded
                                ? 'Hide details'
                                : 'Show details',
                            iconSize: 18,
                            visualDensity: VisualDensity.compact,
                            icon: Icon(
                              _expanded
                                  ? Icons.keyboard_arrow_down_rounded
                                  : Icons.arrow_forward_rounded,
                              color: colors.ink3,
                            ),
                            onPressed: () =>
                                setState(() => _expanded = !_expanded),
                          )
                        : null,
                  ),
                ],
              ),
            ),
          ),
          if (_expanded) _DetailPanel(session: s, colors: colors),
        ],
      ),
    );
  }
}

class _DetailPanel extends ConsumerWidget {
  final Session session;
  final LoomColors colors;

  const _DetailPanel({required this.session, required this.colors});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final executionsAsync = ref.watch(sessionExecutionsProvider(session.id));
    final agents = ref.watch(agentNamesProvider);
    final end = session.completedAt;

    return Container(
      margin: const EdgeInsets.fromLTRB(26, 0, 8, 12),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: colors.sunken,
        borderRadius: BorderRadius.circular(LoomRadius.control),
        border: Border.all(color: colors.line),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _kv('Started', formatTimestamp(session.startedAt)),
          if (end != null) ...[
            _kv('Completed', formatTimestamp(end)),
            _kv('Duration', formatDuration(end - session.startedAt)),
          ],
          const SizedBox(height: 8),
          executionsAsync.when(
            loading: () => const Padding(
              padding: EdgeInsets.symmetric(vertical: 8),
              child: SizedBox(
                width: 16,
                height: 16,
                child: CircularProgressIndicator(strokeWidth: 2),
              ),
            ),
            error: (_, _) => Text(
              'Could not load agent executions.',
              style: TextStyle(fontSize: 13, color: colors.danger),
            ),
            data: (executions) => Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                for (final e in executions)
                  AgentExecutionRow(agentName: _name(e, agents), execution: e),
                const SizedBox(height: 10),
                Row(
                  children: [
                    LoomButton(
                      label: 'View Full Output',
                      variant: LoomButtonVariant.secondary,
                      compact: true,
                      onPressed: () => OutputModal.show(
                        context,
                        text: _fullOutput(executions, agents),
                      ),
                    ),
                    const SizedBox(width: 8),
                    LoomButton(
                      label: 'View Reports',
                      variant: LoomButtonVariant.secondary,
                      compact: true,
                      onPressed: () => ReportModal.show(
                        context,
                        markdown: _reports(executions, agents),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _kv(String k, String v) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 1),
    child: Row(
      children: [
        SizedBox(
          width: 84,
          child: Text(k, style: TextStyle(fontSize: 12.5, color: colors.ink3)),
        ),
        Text(v, style: TextStyle(fontSize: 12.5, color: colors.ink)),
      ],
    ),
  );

  static String _name(AgentExecution e, Map<String, String> agents) =>
      agents[e.agentDefinitionId] ?? 'Unknown agent';

  static String _fullOutput(
    List<AgentExecution> executions,
    Map<String, String> agents,
  ) {
    final parts = [
      for (final e in executions)
        if ((e.output ?? '').isNotEmpty)
          '=== ${_name(e, agents)} ===\n${e.output}',
    ];
    return parts.isEmpty ? 'No output was recorded.' : parts.join('\n\n');
  }

  static String _reports(
    List<AgentExecution> executions,
    Map<String, String> agents,
  ) {
    final parts = [
      for (final e in executions)
        if ((e.report ?? '').isNotEmpty)
          '## ${_name(e, agents)}\n\n${e.report}',
    ];
    return parts.isEmpty
        ? 'No reports were written in this session.'
        : parts.join('\n\n---\n\n');
  }
}

/// Status dot; pulses while the session is running.
class _StatusDot extends StatefulWidget {
  final SessionStatus status;
  final LoomColors colors;

  const _StatusDot({required this.status, required this.colors});

  @override
  State<_StatusDot> createState() => _StatusDotState();
}

class _StatusDotState extends State<_StatusDot>
    with SingleTickerProviderStateMixin {
  late final AnimationController _pulse = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 900),
  );

  @override
  void initState() {
    super.initState();
    _syncPulse();
  }

  @override
  void didUpdateWidget(_StatusDot old) {
    super.didUpdateWidget(old);
    _syncPulse();
  }

  void _syncPulse() {
    if (widget.status == SessionStatus.running) {
      if (!_pulse.isAnimating) _pulse.repeat(reverse: true);
    } else {
      _pulse.stop();
      _pulse.value = 1;
    }
  }

  @override
  void dispose() {
    _pulse.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.colors;
    final color = switch (widget.status) {
      SessionStatus.running => c.accent,
      SessionStatus.completed => c.success,
      SessionStatus.failed => c.danger,
      SessionStatus.partial => c.warning,
      SessionStatus.created => c.ink3,
    };
    return FadeTransition(
      opacity: Tween<double>(begin: 0.3, end: 1).animate(_pulse),
      child: Container(
        width: 9,
        height: 9,
        decoration: BoxDecoration(color: color, shape: BoxShape.circle),
      ),
    );
  }
}
