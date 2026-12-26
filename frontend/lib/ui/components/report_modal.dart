import 'package:flutter/material.dart';
import 'package:loom_ui/ui/components/full_screen_modal.dart';
import 'package:loom_ui/ui/components/markdown_preview.dart';

/// Full-screen modal with a markdown-rendered report.
class ReportModal extends StatelessWidget {
  final String markdown;

  const ReportModal({required this.markdown, super.key});

  static Future<void> show(BuildContext context, {required String markdown}) =>
      showDialog<void>(
        context: context,
        builder: (_) => ReportModal(markdown: markdown),
      );

  @override
  Widget build(BuildContext context) => FullScreenModal(
    title: 'Reports',
    child: MarkdownPreview(data: markdown),
  );
}
