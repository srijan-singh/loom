import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Asks the operator to allow or deny the oldest pending agent permission
/// request. Renders nothing when none is pending.
class PermissionPrompt extends ConsumerStatefulWidget {
  const PermissionPrompt({super.key});

  @override
  ConsumerState<PermissionPrompt> createState() => _PermissionPromptState();
}

class _PermissionPromptState extends ConsumerState<PermissionPrompt> {
  bool _busy = false;
  String? _error;

  Future<void> _answer(PermissionRequest request, bool allow) async {
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await ref
          .read(pendingPermissionsProvider.notifier)
          .resolve(request, allow: allow);
    } catch (e) {
      if (mounted) setState(() => _error = 'Could not send the decision: $e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final pending = ref.watch(pendingPermissionsProvider);
    if (pending.isEmpty) return const SizedBox.shrink();
    final request = pending.first;
    final colors = LoomColors.of(context);

    return Container(
      key: const ValueKey('permission-prompt'),
      width: 360,
      // Leaves the Positioned margin (16 top and bottom) in the window.
      constraints:
          BoxConstraints(maxHeight: MediaQuery.sizeOf(context).height - 32),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: colors.surface,
        border: Border.all(color: colors.lineStrong),
        borderRadius: BorderRadius.circular(LoomRadius.control),
        boxShadow: const [
          BoxShadow(blurRadius: 16, color: Color(0x22000000)),
        ],
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            pending.length > 1
                ? 'Agent needs approval (1 of ${pending.length})'
                : 'Agent needs approval',
            style: TextStyle(
                fontSize: 14, fontWeight: FontWeight.w600, color: colors.ink),
          ),
          const SizedBox(height: 6),
          Flexible(
            child: SingleChildScrollView(
              child: Text(request.description,
                  style: TextStyle(fontSize: 13, color: colors.ink2)),
            ),
          ),
          if (_error != null) ...[
            const SizedBox(height: 6),
            Text(_error!, style: TextStyle(fontSize: 12, color: colors.danger)),
          ],
          const SizedBox(height: 12),
          Row(
            mainAxisAlignment: MainAxisAlignment.end,
            children: [
              LoomButton(
                key: const ValueKey('permission-deny'),
                label: 'Deny',
                variant: LoomButtonVariant.secondary,
                compact: true,
                onPressed: _busy ? null : () => _answer(request, false),
              ),
              const SizedBox(width: 8),
              LoomButton(
                key: const ValueKey('permission-allow'),
                label: 'Allow',
                compact: true,
                onPressed: _busy ? null : () => _answer(request, true),
              ),
            ],
          ),
        ],
      ),
    );
  }
}
