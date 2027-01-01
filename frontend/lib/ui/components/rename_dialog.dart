import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/components/loom_text_field.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Asks for a new name; pops the trimmed name, or null when cancelled.
class RenameDialog extends StatefulWidget {
  final String title;
  final String initial;
  final bool allowEmpty;
  const RenameDialog({
    required this.title,
    required this.initial,
    this.allowEmpty = false,
    super.key,
  });

  @override
  State<RenameDialog> createState() => _RenameDialogState();
}

class _RenameDialogState extends State<RenameDialog> {
  late final _name = TextEditingController(text: widget.initial);

  @override
  void dispose() {
    _name.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final valid = widget.allowEmpty || _name.text.trim().isNotEmpty;

    return Dialog(
      backgroundColor: colors.surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(LoomRadius.window),
        side: BorderSide(color: colors.line),
      ),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 420),
        child: Padding(
          padding: const EdgeInsets.all(LoomSpace.s24),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                widget.title,
                style: TextStyle(
                  fontSize: 16,
                  fontWeight: FontWeight.w600,
                  color: colors.ink,
                ),
              ),
              const SizedBox(height: LoomSpace.s16),
              LoomTextField(
                label: 'Name',
                controller: _name,
                onChanged: (_) => setState(() {}),
              ),
              const SizedBox(height: LoomSpace.s24),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  LoomButton(
                    label: 'Cancel',
                    variant: LoomButtonVariant.secondary,
                    compact: true,
                    onPressed: () => Navigator.of(context).pop(),
                  ),
                  const SizedBox(width: LoomSpace.s8),
                  LoomButton(
                    label: 'Rename',
                    compact: true,
                    onPressed: valid
                        ? () => Navigator.of(context).pop(_name.text.trim())
                        : null,
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}

/// Asks for a name for [session] and saves it; [title] is what it is called now.
Future<void> promptRenameSession(
  BuildContext context,
  Session session,
  String title,
) async {
  // Taken before the await: the row may be gone when the dialog closes.
  final container = ProviderScope.containerOf(context, listen: false);
  final name = await showDialog<String>(
    context: context,
    builder: (_) => RenameDialog(
      title: 'Rename session',
      initial: title,
      allowEmpty: true,
    ),
  );
  if (name == null || name == title) return;
  try {
    await renameSession(container, session, name);
  } on DioException {
    if (context.mounted) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('Could not rename the session.')),
      );
    }
  }
}
