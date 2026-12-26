import 'package:flutter/material.dart';
import 'package:loom_ui/ui/components/empty_state.dart';

/// Canvas tab shell — the canvas itself is built in a later issue.
class CanvasTab extends StatelessWidget {
  const CanvasTab({super.key});

  @override
  Widget build(BuildContext context) => const Padding(
    padding: EdgeInsets.all(28),
    child: EmptyState(
      icon: Icons.account_tree_rounded,
      headline: 'Canvas',
      body: 'The workflow canvas is coming soon.',
    ),
  );
}
