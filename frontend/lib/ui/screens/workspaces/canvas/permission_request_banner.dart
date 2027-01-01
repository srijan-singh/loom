import 'package:flutter/material.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Shows the request exactly as the engine described it. It names no agent:
/// the request carries none, and the definition shown on the canvas may differ
/// from the one the engine ran.
class PermissionRequestBanner extends StatelessWidget {
  final PermissionRequest request;
  final VoidCallback onAllow;
  final VoidCallback onDeny;

  const PermissionRequestBanner({
    required this.request,
    required this.onAllow,
    required this.onDeny,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    return Container(
      constraints: const BoxConstraints(maxHeight: 120),
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
      decoration: BoxDecoration(
        color: colors.warningTint,
        border: Border(
          top: BorderSide(color: colors.warning.withValues(alpha: 0.3)),
        ),
      ),
      child: Row(
        children: [
          const Text('🔐', style: TextStyle(fontSize: 16)),
          const SizedBox(width: 10),
          Expanded(
            child: SingleChildScrollView(
              child: Text.rich(
                TextSpan(
                  style: TextStyle(fontSize: 13, color: colors.ink),
                  children: [
                    TextSpan(
                      text: request.description,
                      style: const TextStyle(fontFamily: 'monospace'),
                    ),
                  ],
                ),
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
