import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/workspace.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/components/loom_text_field.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Name + description form. Creates the workspace (`POST /workspaces`) and
/// pops with it; pops with null when cancelled.
class NewWorkspaceDialog extends ConsumerStatefulWidget {
  const NewWorkspaceDialog({super.key});

  static Future<Workspace?> show(BuildContext context) => showDialog<Workspace>(
    context: context,
    barrierDismissible: false,
    builder: (_) => const NewWorkspaceDialog(),
  );

  @override
  ConsumerState<NewWorkspaceDialog> createState() => _NewWorkspaceDialogState();
}

class _NewWorkspaceDialogState extends ConsumerState<NewWorkspaceDialog> {
  final _name = TextEditingController();
  final _description = TextEditingController();
  bool _saving = false;
  String? _error;

  @override
  void dispose() {
    _name.dispose();
    _description.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    final name = _name.text.trim();
    if (name.isEmpty) {
      setState(() => _error = 'Name is required');
      return;
    }
    setState(() {
      _saving = true;
      _error = null;
    });
    try {
      final description = _description.text.trim();
      final json = await ref
          .read(apiClientProvider)
          .post(
            '/workspaces',
            data: {
              'name': name,
              if (description.isNotEmpty) 'description': description,
            },
          );
      if (mounted) {
        Navigator.of(context)
            .pop(Workspace.fromJson(json as Map<String, dynamic>));
      }
    } on DioException {
      if (mounted) {
        setState(() {
          _saving = false;
          _error = 'Could not create the workspace. Is the engine running?';
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    return PopScope(
      canPop: !_saving,
      child: Dialog(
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
                'New workspace',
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
                errorText: _error,
                onChanged: (_) {
                  if (_error != null) setState(() => _error = null);
                },
              ),
              const SizedBox(height: LoomSpace.s12),
              LoomTextField(
                label: 'Description (optional)',
                controller: _description,
              ),
              const SizedBox(height: LoomSpace.s24),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  LoomButton(
                    label: 'Cancel',
                    variant: LoomButtonVariant.secondary,
                    compact: true,
                    onPressed: _saving
                        ? null
                        : () => Navigator.of(context).pop(),
                  ),
                  const SizedBox(width: LoomSpace.s8),
                  LoomButton(
                    label: 'Create',
                    compact: true,
                    loading: _saving,
                    onPressed: _submit,
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    ));
  }
}
