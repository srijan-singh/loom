import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Inline panel or full-screen editor for creating and updating an [AgentDefinition].
class AgentDetailPanel extends ConsumerStatefulWidget {
  final AgentDefinition? agent;
  final VoidCallback? onClose;
  final void Function(AgentDefinition saved)? onSaved;
  final VoidCallback? onCancel;

  const AgentDetailPanel({
    super.key,
    this.agent,
    this.onClose,
    this.onSaved,
    this.onCancel,
  });

  @override
  ConsumerState<AgentDetailPanel> createState() => _AgentDetailPanelState();
}

class _AgentDetailPanelState extends ConsumerState<AgentDetailPanel> {
  late final TextEditingController _nameCtrl;
  late final TextEditingController _roleCtrl;
  late final TextEditingController _guardrailsCtrl;
  late final TextEditingController _modelCtrl;
  late Set<String> _suggested;
  String? _nameError;
  bool _saving = false;

  bool get _isNew => widget.agent == null;

  @override
  void initState() {
    super.initState();
    _nameCtrl = TextEditingController(text: widget.agent?.name ?? '');
    _roleCtrl = TextEditingController(
      text: widget.agent?.roleDescription ?? '',
    );
    _guardrailsCtrl = TextEditingController(
      text: widget.agent?.guardrails ?? '',
    );
    _modelCtrl = TextEditingController(text: widget.agent?.model ?? '');
    _suggested = {...?widget.agent?.suggestedTools};
  }

  @override
  void didUpdateWidget(covariant AgentDetailPanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.agent?.id != widget.agent?.id) {
      _nameCtrl.text = widget.agent?.name ?? '';
      _roleCtrl.text = widget.agent?.roleDescription ?? '';
      _guardrailsCtrl.text = widget.agent?.guardrails ?? '';
      _modelCtrl.text = widget.agent?.model ?? '';
      _suggested = {...?widget.agent?.suggestedTools};
      _nameError = null;
    }
  }

  @override
  void dispose() {
    _nameCtrl.dispose();
    _roleCtrl.dispose();
    _guardrailsCtrl.dispose();
    _modelCtrl.dispose();
    super.dispose();
  }

  Future<void> _uploadPersona() async {
    final file = await openFile(
      acceptedTypeGroups: const [
        XTypeGroup(label: 'Markdown', extensions: ['md', 'markdown', 'txt']),
      ],
    );
    if (file == null) return;
    try {
      final text = await file.readAsString();
      if (mounted) setState(() => _roleCtrl.text = text);
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('Could not read file: $e')));
      }
    }
  }

  void _cancel() {
    if (widget.onCancel != null) {
      widget.onCancel!();
    } else if (widget.onClose != null) {
      widget.onClose!();
    } else if (Navigator.of(context).canPop()) {
      Navigator.of(context).pop();
    }
  }

  Future<void> _save() async {
    final name = _nameCtrl.text.trim();
    if (name.isEmpty) {
      setState(() {
        _nameError = 'Name is required';
      });
      return;
    }

    setState(() {
      _saving = true;
      _nameError = null;
    });

    try {
      final now = DateTime.now().millisecondsSinceEpoch;
      final AgentDefinition saved;
      if (_isNew) {
        saved = await ref
            .read(agentsProvider.notifier)
            .createAgent(
              AgentDefinition(
                id: '',
                name: name,
                roleDescription: _roleCtrl.text.trim(),
                guardrails: _guardrailsCtrl.text.trim(),
                model: _modelCtrl.text.trim(),
                suggestedTools: _suggested.toList(),
                createdAt: now,
                updatedAt: now,
              ),
            );
      } else {
        final updated = widget.agent!.copyWith(
          name: name,
          roleDescription: _roleCtrl.text.trim(),
          guardrails: _guardrailsCtrl.text.trim(),
          model: _modelCtrl.text.trim(),
          suggestedTools: _suggested.toList(),
          updatedAt: now,
        );
        saved = await ref
            .read(agentsProvider.notifier)
            .updateAgent(widget.agent!.id, updated);
      }

      if (!mounted) return;
      setState(() => _saving = false);

      if (widget.onSaved != null) {
        widget.onSaved!(saved);
      } else if (widget.onClose != null) {
        widget.onClose!();
      } else if (Navigator.of(context).canPop()) {
        Navigator.of(context).pop(saved);
      }
    } catch (e) {
      if (mounted) {
        setState(() => _saving = false);
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text('Save failed: $e')));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);

    final headerTitle = _isNew
        ? 'New Agent'
        : (_nameCtrl.text.isNotEmpty ? _nameCtrl.text : 'Edit Agent');

    return Container(
      color: colors.surface,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // ── Header ────────────────────────────────────────────────────────
          Container(
            padding: const EdgeInsets.symmetric(
              horizontal: LoomSpace.s16,
              vertical: LoomSpace.s12,
            ),
            decoration: BoxDecoration(
              border: Border(bottom: BorderSide(color: colors.line)),
            ),
            child: Row(
              children: [
                Expanded(
                  child: Text(
                    headerTitle,
                    style: TextStyle(
                      fontSize: 16,
                      fontWeight: FontWeight.w600,
                      color: colors.ink,
                    ),
                  ),
                ),
                IconButton(
                  key: const ValueKey('agent-close-btn'),
                  icon: const Icon(Icons.close, size: 18),
                  tooltip: 'Close',
                  onPressed: _cancel,
                ),
              ],
            ),
          ),

          // ── Form content ──────────────────────────────────────────────────
          Expanded(
            child: SingleChildScrollView(
              padding: const EdgeInsets.all(LoomSpace.s16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  // Name (required)
                  _label('Name', colors, isRequired: true),
                  const SizedBox(height: LoomSpace.s4),
                  TextField(
                    key: const ValueKey('agent-name-field'),
                    controller: _nameCtrl,
                    style: TextStyle(fontSize: 14, color: colors.ink),
                    decoration: InputDecoration(
                      hintText: 'Agent name',
                      hintStyle: TextStyle(fontSize: 13, color: colors.ink3),
                      errorText: _nameError,
                      contentPadding: const EdgeInsets.symmetric(
                        horizontal: LoomSpace.s12,
                        vertical: LoomSpace.s12,
                      ),
                      isDense: true,
                      filled: true,
                      fillColor: colors.sunken,
                      border: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(LoomRadius.control),
                        borderSide: BorderSide(color: colors.line),
                      ),
                      enabledBorder: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(LoomRadius.control),
                        borderSide: BorderSide(color: colors.line),
                      ),
                      focusedBorder: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(LoomRadius.control),
                        borderSide: BorderSide(color: colors.accent),
                      ),
                      errorBorder: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(LoomRadius.control),
                        borderSide: BorderSide(color: colors.danger),
                      ),
                      focusedErrorBorder: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(LoomRadius.control),
                        borderSide: BorderSide(color: colors.danger),
                      ),
                    ),
                    onChanged: (v) {
                      if (_nameError != null && v.trim().isNotEmpty) {
                        setState(() => _nameError = null);
                      }
                    },
                  ),
                  const SizedBox(height: LoomSpace.s16),

                  // Role (multiline)
                  Row(
                    children: [
                      Expanded(child: _label('Role Description', colors)),
                      TextButton.icon(
                        key: const ValueKey('agent-upload-btn'),
                        onPressed: _uploadPersona,
                        icon: const Icon(Icons.upload_file, size: 16),
                        label: const Text('Upload Agent.md'),
                      ),
                    ],
                  ),
                  const SizedBox(height: LoomSpace.s4),
                  TextField(
                    key: const ValueKey('agent-role-field'),
                    controller: _roleCtrl,
                    maxLines: 8,
                    minLines: 2,
                    style: TextStyle(fontSize: 14, color: colors.ink),
                    decoration: InputDecoration(
                      hintText: 'Describe what this agent does…',
                      hintStyle: TextStyle(fontSize: 13, color: colors.ink3),
                      contentPadding: const EdgeInsets.symmetric(
                        horizontal: LoomSpace.s12,
                        vertical: LoomSpace.s12,
                      ),
                      isDense: true,
                      filled: true,
                      fillColor: colors.sunken,
                      border: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(LoomRadius.control),
                        borderSide: BorderSide(color: colors.line),
                      ),
                      enabledBorder: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(LoomRadius.control),
                        borderSide: BorderSide(color: colors.line),
                      ),
                      focusedBorder: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(LoomRadius.control),
                        borderSide: BorderSide(color: colors.accent),
                      ),
                    ),
                  ),
                  const SizedBox(height: LoomSpace.s16),

                  // Guardrails
                  _label('Guardrails', colors),
                  const SizedBox(height: LoomSpace.s4),
                  _textField(
                    const ValueKey('agent-guardrails-field'),
                    _guardrailsCtrl,
                    'What the agent must not do, and the scope it stays within…',
                    colors,
                    maxLines: 6,
                  ),
                  const SizedBox(height: LoomSpace.s4),
                  Text(
                    'Added to the prompt. The coding agent is asked to follow '
                    'it; Loom does not enforce it.',
                    style: TextStyle(fontSize: 11, color: colors.ink3),
                  ),
                  const SizedBox(height: LoomSpace.s16),

                  // Model
                  _label('Model', colors),
                  const SizedBox(height: LoomSpace.s4),
                  _textField(
                    const ValueKey('agent-model-field'),
                    _modelCtrl,
                    'Model id, e.g. anthropic/claude-sonnet-4 (blank = default)',
                    colors,
                    maxLines: 1,
                  ),
                  const SizedBox(height: LoomSpace.s4),
                  Text(
                    'Must be a model the coding agent offers. The run fails '
                    'if it is refused.',
                    style: TextStyle(fontSize: 11, color: colors.ink3),
                  ),
                  const SizedBox(height: LoomSpace.s16),

                  // Suggested MCP servers, tools and skills
                  _label('Suggested tools', colors),
                  const SizedBox(height: LoomSpace.s4),
                  _suggestions(colors),
                  const SizedBox(height: LoomSpace.s4),
                  Text(
                    'Names the prompt asks the coding agent to prefer. Loom '
                    'does not enforce them.',
                    style: TextStyle(fontSize: 11, color: colors.ink3),
                  ),
                ],
              ),
            ),
          ),

          // ── Bottom Action Bar ─────────────────────────────────────────────
          Container(
            padding: const EdgeInsets.all(LoomSpace.s16),
            decoration: BoxDecoration(
              border: Border(top: BorderSide(color: colors.line)),
              color: colors.surface,
            ),
            child: Row(
              mainAxisAlignment: MainAxisAlignment.end,
              children: [
                OutlinedButton(
                  key: const ValueKey('agent-cancel-btn'),
                  onPressed: _saving ? null : _cancel,
                  style: OutlinedButton.styleFrom(
                    foregroundColor: colors.ink2,
                    side: BorderSide(color: colors.lineStrong),
                    padding: const EdgeInsets.symmetric(
                      horizontal: LoomSpace.s16,
                      vertical: LoomSpace.s8,
                    ),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(LoomRadius.control),
                    ),
                  ),
                  child: const Text('Cancel'),
                ),
                const SizedBox(width: LoomSpace.s8),
                FilledButton(
                  key: const ValueKey('agent-save-btn'),
                  onPressed: _saving ? null : _save,
                  style: FilledButton.styleFrom(
                    backgroundColor: colors.accent,
                    foregroundColor: colors.onAccent,
                    padding: const EdgeInsets.symmetric(
                      horizontal: LoomSpace.s16,
                      vertical: LoomSpace.s8,
                    ),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(LoomRadius.control),
                    ),
                  ),
                  child: _saving
                      ? SizedBox(
                          width: 14,
                          height: 14,
                          child: CircularProgressIndicator(
                            strokeWidth: 2,
                            color: colors.onAccent,
                          ),
                        )
                      : const Text('Save'),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  /// Chips for what the agent reports, plus any saved name it no longer reports.
  Widget _suggestions(LoomColors colors) {
    final caps = ref.watch(agentCapabilitiesProvider);
    final live = caps.maybeWhen(
      data: (c) => [
        for (final s in c.mcpServers)
          if (s.name.isNotEmpty) s.name,
        for (final cmd in c.commands)
          if (cmd.name.isNotEmpty) cmd.name,
      ],
      orElse: () => <String>[],
    );
    final names = {...live, ..._suggested}.toList();
    return Wrap(
      spacing: LoomSpace.s8,
      runSpacing: LoomSpace.s8,
      children: [
        for (final n in names)
          FilterChip(
            key: ValueKey('agent-suggest-$n'),
            label: Text(n, style: const TextStyle(fontSize: 12)),
            selected: _suggested.contains(n),
            onSelected: (on) =>
                setState(() => on ? _suggested.add(n) : _suggested.remove(n)),
          ),
        if (caps.isLoading)
          Text('Asking the agent…', style: TextStyle(color: colors.ink3)),
        if (!caps.isLoading && caps.hasError)
          Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                'Could not ask the agent what it offers.',
                style: TextStyle(fontSize: 12, color: colors.danger),
              ),
              TextButton(
                key: const ValueKey('agent-capabilities-retry'),
                onPressed: () => ref.invalidate(agentCapabilitiesProvider),
                child: const Text('Retry'),
              ),
            ],
          )
        else if (!caps.isLoading && live.isEmpty)
          Text(
            'The agent reported no MCP servers, tools or skills.',
            style: TextStyle(fontSize: 12, color: colors.ink3),
          ),
      ],
    );
  }

  Widget _textField(
    Key key,
    TextEditingController controller,
    String hint,
    LoomColors colors, {
    required int maxLines,
  }) {
    OutlineInputBorder border(Color c) => OutlineInputBorder(
      borderRadius: BorderRadius.circular(LoomRadius.control),
      borderSide: BorderSide(color: c),
    );
    return TextField(
      key: key,
      controller: controller,
      maxLines: maxLines,
      minLines: maxLines == 1 ? 1 : 2,
      style: TextStyle(fontSize: 14, color: colors.ink),
      decoration: InputDecoration(
        hintText: hint,
        hintStyle: TextStyle(fontSize: 13, color: colors.ink3),
        contentPadding: const EdgeInsets.symmetric(
          horizontal: LoomSpace.s12,
          vertical: LoomSpace.s12,
        ),
        isDense: true,
        filled: true,
        fillColor: colors.sunken,
        border: border(colors.line),
        enabledBorder: border(colors.line),
        focusedBorder: border(colors.accent),
      ),
    );
  }

  Widget _label(String text, LoomColors colors, {bool isRequired = false}) {
    return Row(
      children: [
        Text(
          text,
          style: TextStyle(
            fontSize: 12,
            fontWeight: FontWeight.w600,
            color: colors.ink2,
            letterSpacing: 0.3,
          ),
        ),
        if (isRequired)
          Text(
            ' *',
            style: TextStyle(
              fontSize: 12,
              fontWeight: FontWeight.w600,
              color: colors.danger,
            ),
          ),
      ],
    );
  }
}
