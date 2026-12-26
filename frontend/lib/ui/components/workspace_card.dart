import 'package:flutter/material.dart';
import 'package:loom_ui/models/workspace.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';
import 'package:loom_ui/utils/format.dart';

/// Workspace list item: name, last activity and workflow/session counts.
class WorkspaceCard extends StatelessWidget {
  final Workspace workspace;
  final VoidCallback onTap;

  const WorkspaceCard({
    required this.workspace,
    required this.onTap,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final w = workspace;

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
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
            child: Row(
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        w.name,
                        style: TextStyle(
                          fontSize: 15,
                          fontWeight: FontWeight.w600,
                          color: colors.ink,
                        ),
                      ),
                      const SizedBox(height: 2),
                      Text(
                        'Last active ${relativeTime(w.lastActiveAt ?? w.createdAt)}',
                        style: TextStyle(fontSize: 12.5, color: colors.ink3),
                      ),
                      Text(
                        '${_count(w.workflowCount, 'workflow')} · '
                        '${_count(w.sessionCount, 'session')}',
                        style: TextStyle(fontSize: 12.5, color: colors.ink2),
                      ),
                    ],
                  ),
                ),
                Icon(Icons.arrow_forward_rounded, size: 18, color: colors.ink3),
              ],
            ),
          ),
        ),
      ),
    );
  }

  static String _count(int n, String noun) => '$n $noun${n == 1 ? '' : 's'}';
}
