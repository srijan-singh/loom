import 'package:flutter/material.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class ExecutionStatusBar extends StatefulWidget {
  /// The running session's name, e.g. "Session #2".
  final String title;
  final VoidCallback onStop;

  const ExecutionStatusBar({
    required this.title,
    required this.onStop,
    super.key,
  });

  @override
  State<ExecutionStatusBar> createState() => _ExecutionStatusBarState();
}

class _ExecutionStatusBarState extends State<ExecutionStatusBar>
    with SingleTickerProviderStateMixin {
  late final AnimationController _pulse = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 1000),
  )..repeat(reverse: true);

  @override
  void dispose() {
    _pulse.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    return Container(
      height: 40,
      padding: const EdgeInsets.symmetric(horizontal: 16),
      color: colors.accentTint.withValues(alpha: 0.5),
      child: Row(
        children: [
          AnimatedBuilder(
            animation: _pulse,
            builder: (context, _) => Container(
              width: 8,
              height: 8,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                color: colors.accent.withValues(
                  alpha: 0.4 + (0.6 * _pulse.value),
                ),
                boxShadow: [
                  BoxShadow(
                    color: colors.accent.withValues(
                      alpha: 0.3 * _pulse.value,
                    ),
                    blurRadius: 6,
                    spreadRadius: 2,
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              'Running ${widget.title}',
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(
                fontSize: 13,
                fontWeight: FontWeight.w600,
                color: colors.accentInk,
              ),
            ),
          ),
          const SizedBox(width: 8),
          LoomButton(
            label: 'Stop',
            compact: true,
            variant: LoomButtonVariant.destructive,
            icon: const Icon(Icons.stop_rounded, size: 14),
            onPressed: widget.onStop,
          ),
        ],
      ),
    );
  }
}
