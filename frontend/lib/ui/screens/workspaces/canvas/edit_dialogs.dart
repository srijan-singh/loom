import 'package:flutter/material.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/utils/workflow_editor.dart';

/// Asks for a name. Returns the trimmed text, or null if cancelled or empty.
Future<String?> promptName(
  BuildContext context, {
  required String title,
  required String initial,
}) => showDialog<String>(
  context: context,
  builder: (_) => _EditDialog(title: title, label: initial, agents: null),
);

/// What the agent dialog returns. [contract] is null when it was not offered.
typedef AgentEdit = ({
  String label,
  String agentId,
  EdgeCondition? runWhen,
  String? contract,
  bool verifyContract,
});

/// Edits a node's name and agent, (when [runWhen] is not null) when it runs
/// and (when [contract] is not null) the format its input comes in.
/// Returns null if cancelled.
Future<AgentEdit?> editAgentNode(
  BuildContext context, {
  required String label,
  required String? agentId,
  required List<AgentDefinition> agents,
  EdgeCondition? runWhen,
  String? contract,
  bool verifyContract = false,
}) => showDialog<AgentEdit>(
  context: context,
  builder: (_) => _EditDialog(
    title: 'Edit agent',
    label: label,
    agents: agents,
    agentId: agentId,
    runWhen: runWhen,
    contract: contract,
    verifyContract: verifyContract,
  ),
);

/// Picks the agent to add and, when a node is selected, where it goes.
/// [canBranch] is whether the selected node can have a branch beside it.
Future<({String agentId, AgentPlacement placement})?> addAgentDialog(
  BuildContext context, {
  required List<AgentDefinition> agents,
  required String? selectedLabel,
  required bool canBranch,
  bool isSupervisor = false,
}) => showDialog<({String agentId, AgentPlacement placement})>(
  context: context,
  builder: (_) => _AddAgentDialog(
    agents: agents,
    selectedLabel: selectedLabel,
    canBranch: canBranch,
    isSupervisor: isSupervisor,
  ),
);

String _conditionLabel(EdgeCondition c) => switch (c) {
  EdgeCondition.onFailure => 'Only if the previous agent fails',
  EdgeCondition.always => 'Whatever the previous agent does',
  _ => 'Only if the previous agent succeeds',
};

class _AgentDropdown extends StatelessWidget {
  final List<AgentDefinition> agents;
  final String? value;
  final ValueChanged<String?> onChanged;

  const _AgentDropdown({
    required this.agents,
    required this.value,
    required this.onChanged,
  });

  @override
  Widget build(BuildContext context) => DropdownButton<String>(
    value: value,
    hint: const Text('Agent'),
    isExpanded: true,
    items: [
      for (final a in agents)
        DropdownMenuItem(value: a.id, child: Text(a.name)),
    ],
    onChanged: onChanged,
  );
}

class _EditDialog extends StatefulWidget {
  final String title;
  final String label;

  /// When null only the name is edited.
  final List<AgentDefinition>? agents;
  final String? agentId;

  /// When null the run condition is not editable.
  final EdgeCondition? runWhen;

  /// When null the input format is not editable.
  final String? contract;
  final bool verifyContract;

  const _EditDialog({
    required this.title,
    required this.label,
    required this.agents,
    this.agentId,
    this.runWhen,
    this.contract,
    this.verifyContract = false,
  });

  @override
  State<_EditDialog> createState() => _EditDialogState();
}

class _EditDialogState extends State<_EditDialog> {
  late final TextEditingController _name = TextEditingController(
    text: widget.label,
  );
  late final TextEditingController _contract = TextEditingController(
    text: widget.contract,
  );
  String? _agentId;
  EdgeCondition? _runWhen;
  late bool _verify = widget.verifyContract;

  @override
  void initState() {
    super.initState();
    final agents = widget.agents;
    if (agents != null && agents.any((a) => a.id == widget.agentId)) {
      _agentId = widget.agentId;
    }
    _runWhen = widget.runWhen;
  }

  @override
  void dispose() {
    _name.dispose();
    _contract.dispose();
    super.dispose();
  }

  bool get _valid =>
      _name.text.trim().isNotEmpty &&
      (widget.agents == null || _agentId != null);

  void _save() {
    if (!_valid) return;
    final name = _name.text.trim();
    if (widget.agents == null) {
      Navigator.of(context).pop(name);
    } else {
      Navigator.of(context).pop((
        label: name,
        agentId: _agentId!,
        runWhen: _runWhen,
        contract: widget.contract == null ? null : _contract.text,
        verifyContract: _verify,
      ));
    }
  }

  @override
  Widget build(BuildContext context) {
    final agents = widget.agents;
    return AlertDialog(
      title: Text(widget.title),
      content: SizedBox(
        width: 320,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            TextField(
              controller: _name,
              autofocus: true,
              decoration: const InputDecoration(labelText: 'Name'),
              onChanged: (_) => setState(() {}),
              onSubmitted: (_) => _save(),
            ),
            if (agents != null) ...[
              const SizedBox(height: 16),
              _AgentDropdown(
                agents: agents,
                value: _agentId,
                onChanged: (id) => setState(() => _agentId = id),
              ),
            ],
            if (_runWhen != null) ...[
              const SizedBox(height: 8),
              DropdownButton<EdgeCondition>(
                value: _runWhen,
                isExpanded: true,
                items: [
                  for (final c in const [
                    EdgeCondition.onSuccess,
                    EdgeCondition.onFailure,
                    EdgeCondition.always,
                  ])
                    DropdownMenuItem(value: c, child: Text(_conditionLabel(c))),
                ],
                onChanged: (c) => setState(() => _runWhen = c),
              ),
            ],
            if (widget.contract != null) ...[
              const SizedBox(height: 8),
              TextField(
                controller: _contract,
                minLines: 2,
                maxLines: 5,
                decoration: const InputDecoration(
                  labelText: 'Input format',
                  helperText:
                      'What this agent expects from the previous one. '
                      'Both agents are told.',
                  helperMaxLines: 2,
                ),
                onChanged: (_) => setState(() {}),
              ),
              CheckboxListTile(
                contentPadding: EdgeInsets.zero,
                controlAffinity: ListTileControlAffinity.leading,
                title: const Text('Check the format before handing over'),
                value: _verify && _contract.text.trim().isNotEmpty,
                onChanged: _contract.text.trim().isEmpty
                    ? null
                    : (v) => setState(() => _verify = v ?? false),
              ),
            ],
          ],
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
          onPressed: _valid ? _save : null,
        ),
      ],
    );
  }
}

class _AddAgentDialog extends StatefulWidget {
  final List<AgentDefinition> agents;
  final String? selectedLabel;
  final bool canBranch;
  final bool isSupervisor;

  const _AddAgentDialog({
    required this.agents,
    required this.selectedLabel,
    required this.canBranch,
    required this.isSupervisor,
  });

  @override
  State<_AddAgentDialog> createState() => _AddAgentDialogState();
}

class _AddAgentDialogState extends State<_AddAgentDialog> {
  late String _agentId = widget.agents.first.id;
  AgentPlacement _placement = AgentPlacement.after;

  @override
  Widget build(BuildContext context) {
    final selected = widget.selectedLabel;
    return AlertDialog(
      title: const Text('Add agent'),
      content: SizedBox(
        width: 360,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            _AgentDropdown(
              agents: widget.agents,
              value: _agentId,
              onChanged: (id) => setState(() => _agentId = id ?? _agentId),
            ),
            const SizedBox(height: 12),
            if (widget.isSupervisor)
              Text(
                'It will be added as a worker that the supervisor can '
                'dispatch to.',
                style: Theme.of(context).textTheme.bodySmall,
              )
            else if (selected == null)
              Text(
                'It will be added before End. Select a node first to place it '
                'after that node.',
                style: Theme.of(context).textTheme.bodySmall,
              )
            else if (!widget.canBranch)
              Text(
                'It will run right after "$selected".',
                style: Theme.of(context).textTheme.bodySmall,
              )
            else ...[
              SegmentedButton<AgentPlacement>(
                segments: const [
                  ButtonSegment(
                    value: AgentPlacement.after,
                    label: Text('After'),
                  ),
                  ButtonSegment(
                    value: AgentPlacement.branch,
                    label: Text('Branch'),
                  ),
                ],
                selected: {_placement},
                onSelectionChanged: (s) => setState(() => _placement = s.first),
              ),
              const SizedBox(height: 8),
              Text(
                _placement == AgentPlacement.after
                    ? 'It will run right after "$selected".'
                    : 'It will run beside "$selected": same input, same '
                          'next agents. Edit it to change when it runs.',
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ],
          ],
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
          label: 'Add',
          compact: true,
          onPressed: () =>
              Navigator.of(context)
                  .pop((agentId: _agentId, placement: _placement)),
        ),
      ],
    );
  }
}
