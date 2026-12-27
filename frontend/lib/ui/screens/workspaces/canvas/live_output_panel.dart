import 'package:flutter/material.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class LiveOutputPanel extends StatefulWidget {
  final String title;
  final String? subtitle;
  final List<String> tokens;
  final VoidCallback onClose;

  const LiveOutputPanel({
    required this.title,
    this.subtitle,
    this.tokens = const [],
    required this.onClose,
    super.key,
  });

  @override
  State<LiveOutputPanel> createState() => _LiveOutputPanelState();
}

class _LiveOutputPanelState extends State<LiveOutputPanel> {
  final ScrollController _scrollController = ScrollController();

  @override
  void didUpdateWidget(covariant LiveOutputPanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.tokens.length != oldWidget.tokens.length) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (_scrollController.hasClients) {
          _scrollController.animateTo(
            _scrollController.position.maxScrollExtent,
            duration: const Duration(milliseconds: 100),
            curve: Curves.easeOut,
          );
        }
      });
    }
  }

  @override
  void dispose() {
    _scrollController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final outputText = widget.tokens.join();

    return Container(
      height: MediaQuery.of(context).size.height * 0.3,
      constraints: const BoxConstraints(minHeight: 180, maxHeight: 320),
      decoration: BoxDecoration(
        color: colors.surface,
        border: Border(
          top: BorderSide(color: colors.lineStrong),
        ),
        boxShadow: [
          BoxShadow(
            color: Colors.black.withValues(alpha: 0.08),
            blurRadius: 10,
            offset: const Offset(0, -3),
          ),
        ],
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // Header
          Container(
            height: 38,
            padding: const EdgeInsets.symmetric(horizontal: 16),
            decoration: BoxDecoration(
              color: colors.sunken,
              border: Border(
                bottom: BorderSide(color: colors.line),
              ),
            ),
            child: Row(
              children: [
                Icon(Icons.terminal_rounded, size: 16, color: colors.ink2),
                const SizedBox(width: 8),
                Text(
                  widget.title,
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w600,
                    color: colors.ink,
                  ),
                ),
                if (widget.subtitle != null && widget.subtitle!.isNotEmpty) ...[
                  const SizedBox(width: 8),
                  Text(
                    '(${widget.subtitle})',
                    style: TextStyle(fontSize: 12, color: colors.ink3),
                  ),
                ],
                const Spacer(),
                IconButton(
                  icon: const Icon(Icons.close_rounded, size: 16),
                  tooltip: 'Close Output',
                  onPressed: widget.onClose,
                  padding: EdgeInsets.zero,
                  constraints: const BoxConstraints(minWidth: 28, minHeight: 28),
                ),
              ],
            ),
          ),
          // Body
          Expanded(
            child: Container(
              color: colors.bg,
              padding: const EdgeInsets.all(12),
              child: outputText.isEmpty
                  ? Center(
                      child: Text(
                        'Waiting for agent output...',
                        style: TextStyle(
                          fontSize: 12,
                          color: colors.ink3,
                          fontStyle: FontStyle.italic,
                        ),
                      ),
                    )
                  : SingleChildScrollView(
                      controller: _scrollController,
                      child: SelectableText(
                        outputText,
                        style: TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 12,
                          height: 1.4,
                          color: colors.ink,
                        ),
                      ),
                    ),
            ),
          ),
        ],
      ),
    );
  }
}
