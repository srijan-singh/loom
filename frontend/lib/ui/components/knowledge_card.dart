import 'package:flutter/material.dart';
import 'package:loom_ui/models/workspace_knowledge.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Knowledge list item: title, byline and a two-line content preview.
class KnowledgeCard extends StatelessWidget {
  final WorkspaceKnowledge entry;

  /// "AgentName · Session #N"; null when the source is unknown.
  final String? byline;
  final VoidCallback onTap;

  const KnowledgeCard({
    required this.entry,
    required this.byline,
    required this.onTap,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    return Padding(
      padding: const EdgeInsets.only(bottom: LoomSpace.s8),
      child: Material(
        color: colors.surface,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(LoomRadius.card),
          side: BorderSide(color: colors.line),
        ),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: onTap,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
            child: Row(
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        entry.title,
                        style: TextStyle(
                          fontSize: 14.5,
                          fontWeight: FontWeight.w600,
                          color: colors.ink,
                        ),
                      ),
                      if (byline != null)
                        Text(
                          byline!,
                          style: TextStyle(fontSize: 12.5, color: colors.ink3),
                        ),
                      const SizedBox(height: 4),
                      Text(
                        entry.content,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 13, color: colors.ink2),
                      ),
                    ],
                  ),
                ),
                const SizedBox(width: 8),
                Icon(Icons.arrow_forward_rounded, size: 18, color: colors.ink3),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
