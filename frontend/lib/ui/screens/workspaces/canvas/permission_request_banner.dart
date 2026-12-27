import 'package:flutter/material.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class PermissionRequestBanner extends StatelessWidget {
  final PermissionRequest request;
  final String? agentName;
  final VoidCallback onAllow;
  final VoidCallback onDeny;

  const PermissionRequestBanner({
    required this.request,
    this.agentName,
    required this.onAllow,
    required this.onDeny,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final subject = agentName != null && agentName!.isNotEmpty
        ? '$agentName wants to run: '
        : '';

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
      decoration: BoxDecoration(
        color: colors.warningTint,
        border: Border(
          bottom: BorderSide(color: colors.warning.withValues(alpha: 0.3)),
        ),
      ),
      child: Row(
        children: [
          const Text('🔐', style: TextStyle(fontSize: 16)),
          const SizedBox(width: 10),
          Expanded(
            child: Text.rich(
              TextSpan(
                style: TextStyle(fontSize: 13, color: colors.ink),
                children: [
                  if (subject.isNotEmpty)
                    TextSpan(
                      text: subject,
                      style: const TextStyle(fontWeight: FontWeight.w600),
                    ),
                  TextSpan(
                    text: request.description,
                    style: const TextStyle(fontFamily: 'monospace'),
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(width: 12),
          LoomButton(
            label: 'Deny',
            compact: true,
            variant: LoomButtonVariant.secondary,
            onPressed: onDeny,
          ),
          const SizedBox(width: 8),
          LoomButton(
            label: 'Allow',
            compact: true,
            variant: LoomButtonVariant.primary,
            onPressed: onAllow,
          ),
        ],
      ),
    );
  }
}
