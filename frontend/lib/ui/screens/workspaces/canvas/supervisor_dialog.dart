import 'package:flutter/material.dart';
import 'package:loom_ui/ui/components/loom_button.dart';

const _privilegeLabels = {
  '': 'As set for the workflow',
  'ask': 'Ask every time',
  'read': 'Read and search',
  'write': 'Also edit files',
  'commands': 'Also run commands',
};

/// Edits the charter of a supervisor workflow: what it supervises, what it
/// enforces and what its workers may do. [initial] is `metadata.supervisor`.
/// Returns the new value, or null if cancelled.
Future<Map<String, dynamic>?> editSupervisorCharter(
  BuildContext context,
  Map<String, dynamic>? initial,
) => showDialog<Map<String, dynamic>>(
  context: context,
  builder: (_) => _SupervisorDialog(initial: initial ?? const {}),
);

class _SupervisorDialog extends StatefulWidget {
  final Map<String, dynamic> initial;

  const _SupervisorDialog({required this.initial});

  @override
  State<_SupervisorDialog> createState() => _SupervisorDialogState();
}

class _SupervisorDialogState extends State<_SupervisorDialog> {
  late final _scope = TextEditingController(
    text: widget.initial['scope'] as String?,
  );
  late final _guardrails = TextEditingController(
    text: widget.initial['guardrails'] as String?,
  );
  late String _privileges =
      _privilegeLabels.containsKey(widget.initial['privileges'])
      ? widget.initial['privileges'] as String
      : '';
  late bool _verifyWorkers = widget.initial['verifyWorkers'] == true;
  late bool _reviewDecisions = widget.initial['reviewDecisions'] == true;

  @override
  void dispose() {
    _scope.dispose();
    _guardrails.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    title: const Text('Supervisor'),
    content: SizedBox(
      width: 420,
      child: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            TextField(
              controller: _scope,
              minLines: 2,
              maxLines: 5,
              decoration: const InputDecoration(
                labelText: 'What it supervises',
              ),
            ),
            const SizedBox(height: 8),
            TextField(
              controller: _guardrails,
              minLines: 2,
              maxLines: 5,
              decoration: const InputDecoration(
                labelText: 'Guardrails it enforces',
              ),
            ),
            const SizedBox(height: 8),
            DropdownButton<String>(
              value: _privileges,
              isExpanded: true,
              items: [
                for (final e in _privilegeLabels.entries)
                  DropdownMenuItem(
                    value: e.key,
                    child: Text('Workers may: ${e.value}'),
                  ),
              ],
              onChanged: (v) => setState(() => _privileges = v ?? ''),
            ),
            CheckboxListTile(
              contentPadding: EdgeInsets.zero,
              controlAffinity: ListTileControlAffinity.leading,
              title: const Text('Workers check their answer first'),
              value: _verifyWorkers,
              onChanged: (v) => setState(() => _verifyWorkers = v ?? false),
            ),
            CheckboxListTile(
              contentPadding: EdgeInsets.zero,
              controlAffinity: ListTileControlAffinity.leading,
              title: const Text('I review each decision'),
              value: _reviewDecisions,
              onChanged: (v) => setState(() => _reviewDecisions = v ?? false),
            ),
          ],
        ),
      ),
    ),
    actions: [
      LoomButton(
        label: 'Cancel',
        variant: LoomButtonVariant.secondary,
        compact: true,
        onPressed: () => Navigator.of(context).pop(),
      ),
      LoomButton(
        label: 'Save',
        compact: true,
        onPressed: () => Navigator.of(context).pop({
          'scope': _scope.text.trim(),
          'guardrails': _guardrails.text.trim(),
          if (_privileges.isNotEmpty) 'privileges': _privileges,
          'verifyWorkers': _verifyWorkers,
          'reviewDecisions': _reviewDecisions,
        }),
      ),
    ],
  );
}
