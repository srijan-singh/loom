import 'package:flutter/material.dart';
import 'package:loom_ui/ui/components/full_screen_modal.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Full-screen modal with scrollable raw output text.
class OutputModal extends StatelessWidget {
  final String text;

  const OutputModal({required this.text, super.key});

  static Future<void> show(BuildContext context, {required String text}) =>
      showDialog<void>(
        context: context,
        builder: (_) => OutputModal(text: text),
      );

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    return FullScreenModal(
      title: 'Full output',
      child: SelectableText(
        text,
        style: TextStyle(
          fontFamily: 'monospace',
          fontSize: 13,
          height: 1.5,
          color: colors.ink,
        ),
      ),
    );
  }
}
