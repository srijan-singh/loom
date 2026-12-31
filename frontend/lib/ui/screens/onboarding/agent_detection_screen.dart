import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/agent_config.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/agent_detector.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/components/loom_text_field.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

final agentDetectorProvider = Provider<AgentDetector>((_) => AgentDetector());

/// Route: /onboarding/agent  (Step 1 of 2)
///
/// Detects whether OpenCode, the only supported coding agent (D-016), is
/// installed and lets the user pick it (or enter its path manually).
class AgentDetectionScreen extends ConsumerStatefulWidget {
  const AgentDetectionScreen({super.key});

  @override
  ConsumerState<AgentDetectionScreen> createState() =>
      _AgentDetectionScreenState();
}

class _AgentDetectionScreenState extends ConsumerState<AgentDetectionScreen> {
  /// null value = detection still running; key present with null result = not found.
  final Map<String, DetectedAgent?> _results = {};
  final Set<String> _pending = {};
  final _otherController = TextEditingController();
  Timer? _debounce;

  String? _selected;
  DetectedAgent? _otherResult;
  bool _otherPending = false;
  bool _saveFailed = false;
  bool _saving = false;

  @override
  void initState() {
    super.initState();
    _detectAll();
  }

  @override
  void dispose() {
    _debounce?.cancel();
    _otherController.dispose();
    super.dispose();
  }

  Future<void> _detectAll() async {
    final detector = ref.read(agentDetectorProvider);
    setState(() {
      _pending.addAll(knownAgents.map((a) => a.id));
      _results.clear();
    });
    await Future.wait(knownAgents.map((agent) async {
      final found = await detector.detect(agent.binary);
      if (!mounted) return;
      setState(() {
        _pending.remove(agent.id);
        _results[agent.id] = found;
        if (found != null && _selected == null) _selected = agent.id;
      });
    }));
  }

  void _onOtherChanged(String value) {
    _debounce?.cancel();
    setState(() {
      _otherResult = null;
      _otherPending = value.trim().isNotEmpty;
    });
    _debounce = Timer(const Duration(milliseconds: 400), () async {
      final found = await ref.read(agentDetectorProvider).detect(value);
      if (!mounted || _otherController.text != value) return;
      setState(() {
        _otherResult = found;
        _otherPending = false;
      });
    });
  }

  /// Whether a manually entered executable is named `opencode`. Anything else
  /// is not a supported agent.
  static bool _isOpenCode(String path) {
    final name = path
        .split(RegExp(r'[\\/]'))
        .last
        .toLowerCase()
        .replaceFirst(RegExp(r'\.(exe|cmd|bat)$'), '');
    return name == 'opencode';
  }

  AgentConfig? get _config {
    if (_selected == otherAgentId) {
      final r = _otherResult;
      return r == null || !_isOpenCode(r.path)
          ? null
          : AgentConfig(type: 'opencode', path: r.path);
    }
    final r = _results[_selected];
    return r == null ? null : AgentConfig(type: _selected!, path: r.path);
  }

  Future<void> _connect() async {
    final config = _config;
    if (config == null || _saving) return;
    _saving = true;
    final bool saved;
    try {
      final storage = ref.read(storageServiceProvider);
      // A replacement agent is untested: onboarding stays incomplete until the
      // test screen succeeds, or the router would skip the test.
      await storage.resetOnboarding();
      saved = await storage.saveAgentConfig(config);
    } finally {
      _saving = false;
    }
    if (!mounted) return;
    if (!saved) {
      setState(() => _saveFailed = true);
      return;
    }
    context.go(Routes.onboardingAgentTest);
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final canConnect = _config != null;

    return Scaffold(
      backgroundColor: colors.bg,
      body: CallbackShortcuts(
        bindings: {
          const SingleActivator(LogicalKeyboardKey.enter): () {
            if (canConnect) _connect();
          },
        },
        child: Focus(
          autofocus: true,
          child: Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 480),
              child: SingleChildScrollView(
                padding: const EdgeInsets.all(48),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        GestureDetector(
                          onTap: () => context.go(Routes.onboardingWelcome),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(Icons.arrow_back_ios_new_rounded,
                                  size: 14, color: colors.ink2),
                              const SizedBox(width: 4),
                              Text('Back',
                                  style: TextStyle(
                                      fontSize: 13, color: colors.ink2)),
                            ],
                          ),
                        ),
                        const Spacer(),
                        Text('Step 1 of 2',
                            style:
                                TextStyle(fontSize: 12, color: colors.ink3)),
                      ],
                    ),
                    const SizedBox(height: 24),
                    Text('Choose your coding agent',
                        style: Theme.of(context).textTheme.titleLarge),
                    const SizedBox(height: 6),
                    Text(
                      'Loom runs your workflows with OpenCode installed on this machine. '
                      'OpenCode keeps its own sign-in.',
                      style: TextStyle(fontSize: 13.5, color: colors.ink2),
                    ),
                    const SizedBox(height: 24),
                    for (final agent in knownAgents) ...[
                      _AgentRow(
                        key: ValueKey('agent-row-${agent.id}'),
                        label: agent.label,
                        selected: _selected == agent.id,
                        pending: _pending.contains(agent.id),
                        detected: _results[agent.id],
                        onTap: _results[agent.id] == null
                            ? null
                            : () => setState(() => _selected = agent.id),
                      ),
                      const SizedBox(height: 8),
                    ],
                    _AgentRow(
                      key: const ValueKey('agent-row-other'),
                      label: 'OpenCode at another path',
                      selected: _selected == otherAgentId,
                      pending: false,
                      detected: null,
                      detail: 'Enter the path to the opencode executable',
                      onTap: () => setState(() => _selected = otherAgentId),
                    ),
                    if (_selected == otherAgentId) ...[
                      const SizedBox(height: 12),
                      LoomTextField(
                        label: 'Executable path',
                        hint: '/usr/local/bin/opencode',
                        controller: _otherController,
                        onChanged: _onOtherChanged,
                      ),
                      const SizedBox(height: 6),
                      if (_otherPending)
                        Text('Checking…',
                            style:
                                TextStyle(fontSize: 12, color: colors.ink3))
                      else if (_otherResult != null &&
                          !_isOpenCode(_otherResult!.path))
                        Text('Loom supports OpenCode only',
                            style:
                                TextStyle(fontSize: 12, color: colors.danger))
                      else if (_otherResult != null)
                        Text('Found ${_otherResult!.version}',
                            style: TextStyle(
                                fontSize: 12, color: colors.success))
                      else if (_otherController.text.trim().isNotEmpty)
                        Text('Not found or not executable',
                            style:
                                TextStyle(fontSize: 12, color: colors.danger)),
                    ],
                    const SizedBox(height: 24),
                    if (_saveFailed) ...[
                      Text('Could not save your selection. Try again.',
                          style: TextStyle(fontSize: 12, color: colors.danger)),
                      const SizedBox(height: 8),
                    ],
                    SizedBox(
                      width: double.infinity,
                      child: LoomButton(
                        label: _saveFailed ? 'Retry' : 'Connect',
                        onPressed: canConnect ? _connect : null,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _AgentRow extends StatelessWidget {
  final String label;
  final bool selected;
  final bool pending;
  final DetectedAgent? detected;
  final String? detail;
  final VoidCallback? onTap;

  const _AgentRow({
    required this.label,
    required this.selected,
    required this.pending,
    required this.detected,
    this.detail,
    this.onTap,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final String status;
    final Color statusColor;
    if (pending) {
      status = 'Detecting…';
      statusColor = colors.ink3;
    } else if (detected != null) {
      status = 'Found ${detected!.version}';
      statusColor = colors.success;
    } else if (detail != null) {
      status = detail!;
      statusColor = colors.ink3;
    } else {
      status = 'Not installed';
      statusColor = colors.ink3;
    }

    return Opacity(
      opacity: onTap == null ? 0.6 : 1,
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(LoomRadius.card),
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
          decoration: BoxDecoration(
            color: selected ? colors.accentTint : colors.surface,
            borderRadius: BorderRadius.circular(LoomRadius.card),
            border: Border.all(
                color: selected ? colors.accent : colors.lineStrong),
          ),
          child: Row(
            children: [
              Icon(
                selected
                    ? Icons.radio_button_checked
                    : Icons.radio_button_unchecked,
                size: 18,
                color: selected ? colors.accent : colors.ink3,
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Text(label,
                    style: TextStyle(
                        fontSize: 14,
                        fontWeight: FontWeight.w500,
                        color: colors.ink)),
              ),
              Flexible(
                child: Text(status,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 12.5, color: statusColor)),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
