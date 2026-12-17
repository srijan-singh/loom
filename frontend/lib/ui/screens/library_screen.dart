import 'package:flutter/material.dart';
import 'package:loom_ui/ui/screens/library/agents_tab_view.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Top-level Library screen hosting the agent definitions view.
class LibraryScreen extends StatelessWidget {
  const LibraryScreen({super.key});

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    return Scaffold(backgroundColor: colors.bg, body: const AgentsTabView());
  }
}
