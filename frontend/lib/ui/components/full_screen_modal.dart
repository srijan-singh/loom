import 'package:flutter/material.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Full-screen dialog frame: title bar with a close button and a scrollable body.
class FullScreenModal extends StatelessWidget {
  final String title;
  final Widget child;

  const FullScreenModal({required this.title, required this.child, super.key});

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    return Dialog.fullscreen(
      backgroundColor: colors.bg,
      child: Column(
        children: [
          Container(
            height: 52,
            padding: const EdgeInsets.symmetric(horizontal: 8),
            decoration: BoxDecoration(
              color: colors.surface,
              border: Border(bottom: BorderSide(color: colors.line)),
            ),
            child: Row(
              children: [
                IconButton(
                  tooltip: 'Close',
                  icon: Icon(Icons.close_rounded, color: colors.ink2),
                  onPressed: () => Navigator.of(context).pop(),
                ),
                Text(
                  title,
                  style: TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.w600,
                    color: colors.ink,
                  ),
                ),
              ],
            ),
          ),
          Expanded(
            child: SingleChildScrollView(
              padding: const EdgeInsets.all(LoomSpace.s24),
              child: SizedBox(width: double.infinity, child: child),
            ),
          ),
        ],
      ),
    );
  }
}
