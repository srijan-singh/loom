import 'dart:math' as math;
import 'package:flutter/material.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class NodeWidget extends StatefulWidget {
  final WorkflowNode node;
  final AgentExecutionStatus status;
  final String? agentName;
  final bool isSelected;
  final VoidCallback onTap;

  const NodeWidget({
    required this.node,
    required this.status,
    this.agentName,
    this.isSelected = false,
    required this.onTap,
    super.key,
  });

  @override
  State<NodeWidget> createState() => _NodeWidgetState();
}

class _NodeWidgetState extends State<NodeWidget>
    with SingleTickerProviderStateMixin {
  late final AnimationController _pulseController = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 1200),
  );

  @override
  void initState() {
    super.initState();
    if (widget.status == AgentExecutionStatus.running) {
      _pulseController.repeat();
    }
  }

  @override
  void didUpdateWidget(covariant NodeWidget oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.status == AgentExecutionStatus.running) {
      if (!_pulseController.isAnimating) {
        _pulseController.repeat();
      }
    } else {
      if (_pulseController.isAnimating) {
        _pulseController.stop();
        _pulseController.reset();
      }
    }
  }

  @override
  void dispose() {
    _pulseController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final status = widget.status;

    return AnimatedBuilder(
      animation: _pulseController,
      builder: (context, child) {
        // Border width pulses from 1.5 to 3.0 via sin curve
        final pulseFactor =
            (math.sin(_pulseController.value * 2 * math.pi) + 1) / 2; // 0..1
        final borderWidth = status == AgentExecutionStatus.running
            ? 1.5 + (1.5 * pulseFactor)
            : 1.5;

        final Color bg = switch (status) {
          AgentExecutionStatus.waiting => colors.sunken.withValues(alpha: 0.6),
          AgentExecutionStatus.queued => colors.sunken,
          AgentExecutionStatus.running => Colors.white,
          AgentExecutionStatus.completed => const Color(0xFFF0FDF4),
          AgentExecutionStatus.failed => const Color(0xFFFEF2F2),
        };

        final Color borderColor = switch (status) {
          AgentExecutionStatus.waiting => colors.line,
          AgentExecutionStatus.queued => colors.lineStrong,
          AgentExecutionStatus.running => const Color(0xFF2563EB),
          AgentExecutionStatus.completed => colors.success,
          AgentExecutionStatus.failed => colors.danger,
        };

        final double opacity =
            status == AgentExecutionStatus.waiting ? 0.4 : 1.0;

        return Opacity(
          opacity: opacity,
          child: GestureDetector(
            onTap: widget.onTap,
            child: Container(
              width: 180,
              height: 72,
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
              decoration: BoxDecoration(
                color: bg,
                borderRadius: BorderRadius.circular(8),
                border: Border.all(
                  color: widget.isSelected ? colors.accent : borderColor,
                  width: widget.isSelected ? borderWidth + 0.5 : borderWidth,
                ),
                boxShadow: [
                  if (status == AgentExecutionStatus.running)
                    BoxShadow(
                      color: const Color(0xFF2563EB).withValues(alpha: 0.25),
                      blurRadius: 8,
                      spreadRadius: 1,
                    )
                  else if (widget.isSelected)
                    BoxShadow(
                      color: colors.accent.withValues(alpha: 0.2),
                      blurRadius: 6,
                    ),
                ],
              ),
              child: Stack(
                children: [
                  Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      Text(
                        widget.node.label.isNotEmpty
                            ? widget.node.label
                            : widget.node.id,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(
                          fontSize: 13,
                          fontWeight: status == AgentExecutionStatus.running
                              ? FontWeight.bold
                              : FontWeight.w600,
                          color: colors.ink,
                        ),
                      ),
                      const SizedBox(height: 3),
                      if (widget.agentName != null &&
                          widget.agentName!.isNotEmpty)
                        Row(
                          children: [
                            Icon(
                              Icons.smart_toy_outlined,
                              size: 13,
                              color: colors.ink3,
                            ),
                            const SizedBox(width: 4),
                            Expanded(
                              child: Text(
                                widget.agentName!,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(
                                  fontSize: 11,
                                  color: colors.ink2,
                                ),
                              ),
                            ),
                          ],
                        )
                      else
                        Text(
                          widget.node.nodeType.name.toUpperCase(),
                          style: TextStyle(
                            fontSize: 10,
                            letterSpacing: 0.5,
                            color: colors.ink3,
                            fontWeight: FontWeight.w500,
                          ),
                        ),
                    ],
                  ),
                  Positioned(
                    top: 0,
                    right: 0,
                    child: switch (status) {
                      AgentExecutionStatus.completed => Icon(
                          Icons.check_circle_rounded,
                          size: 16,
                          color: colors.success,
                        ),
                      AgentExecutionStatus.failed => Icon(
                          Icons.cancel_rounded,
                          size: 16,
                          color: colors.danger,
                        ),
                      AgentExecutionStatus.running => SizedBox(
                          width: 12,
                          height: 12,
                          child: CircularProgressIndicator(
                            strokeWidth: 2,
                            valueColor: AlwaysStoppedAnimation(
                              const Color(0xFF2563EB),
                            ),
                          ),
                        ),
                      _ => const SizedBox.shrink(),
                    },
                  ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}
