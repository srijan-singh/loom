import 'dart:async';

import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/agent_config.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// Route: /onboarding/agent/test  (Step 2 of 2)
///
/// Restarts the engine with the agent saved on the previous step and
/// `--verify-agent`, then waits for the engine to report on `/health` whether it
/// connected (ACP handshake plus a real model answer) or failed.
class AgentTestScreen extends ConsumerStatefulWidget {
  const AgentTestScreen({super.key});

  @override
  ConsumerState<AgentTestScreen> createState() => _AgentTestScreenState();
}

class _AgentTestScreenState extends ConsumerState<AgentTestScreen> {
  static const _pollInterval = Duration(seconds: 1);
  // A local model may need minutes to load before it answers.
  static const _timeout = Duration(minutes: 4);

  bool _testing = true;
  String? _version;
  String? _error;

  @override
  void initState() {
    super.initState();
    _runTest();
  }

  Future<void> _runTest() async {
    final config = ref.read(storageServiceProvider).loadAgentConfig();
    if (config == null) {
      setState(() {
        _testing = false;
        _error = 'No agent selected.';
      });
      return;
    }
    setState(() {
      _testing = true;
      _error = null;
    });

    final result = await _connect(config);
    if (!mounted) return;
    setState(() {
      _testing = false;
      _version = result.version;
      _error = result.error;
    });
  }

  Future<({String? version, String? error})> _connect(AgentConfig config) async {
    try {
      await ref
          .read(engineProcessServiceProvider)
          .restart(agent: config, verifyAgent: true);
    } catch (e) {
      return (version: null, error: 'Could not restart the Loom engine: $e');
    }

    final deadline = DateTime.now().add(_timeout);
    while (mounted && DateTime.now().isBefore(deadline)) {
      try {
        final status = await ref.read(apiClientProvider).getAgentStatus();
        if (status == null) {
          return (version: null, error: 'The engine did not start an agent.');
        }
        switch (status.state) {
          case AgentConnectionState.connected:
            return (version: status.version ?? 'unknown', error: null);
          case AgentConnectionState.failed:
            return (
              version: null,
              error: status.error ?? 'The agent could not be reached.'
            );
          case AgentConnectionState.connecting:
            break;
        }
      } on DioException {
        // Engine not answering yet; keep polling until the deadline.
      }
      await Future<void>.delayed(_pollInterval);
    }
    return (version: null, error: 'The agent did not answer in time.');
  }

  Future<void> _continue() async {
    await ref.read(storageServiceProvider).completeOnboarding();
    if (!mounted) return;
    context.go(Routes.dashboard);
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final succeeded = !_testing && _error == null;

    return Scaffold(
      backgroundColor: colors.bg,
      body: CallbackShortcuts(
        bindings: {
          const SingleActivator(LogicalKeyboardKey.enter): () {
            if (succeeded) _continue();
          },
        },
        child: Focus(
          autofocus: true,
          child: Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 480),
              child: Padding(
                padding: const EdgeInsets.all(48),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Align(
                      alignment: Alignment.centerRight,
                      child: Text('Step 2 of 2',
                          style: TextStyle(fontSize: 12, color: colors.ink3)),
                    ),
                    const SizedBox(height: 24),
                    Text(
                      _testing
                          ? 'Testing your agent…'
                          : succeeded
                              ? 'Agent connected'
                              : 'Agent test failed',
                      style: Theme.of(context).textTheme.titleLarge,
                    ),
                    const SizedBox(height: 16),
                    if (_testing)
                      LinearProgressIndicator(
                        key: const ValueKey('agent-test-progress'),
                        color: colors.accent,
                        backgroundColor: colors.line,
                      )
                    else if (succeeded)
                      Row(
                        children: [
                          Icon(Icons.check_circle,
                              size: 18, color: colors.success),
                          const SizedBox(width: 8),
                          Flexible(
                            child: Text(_version ?? '',
                                key: const ValueKey('agent-test-version'),
                                style: TextStyle(
                                    fontSize: 14, color: colors.ink2)),
                          ),
                        ],
                      )
                    else
                      Text(_error ?? '',
                          key: const ValueKey('agent-test-error'),
                          style: TextStyle(fontSize: 13.5, color: colors.danger)),
                    const SizedBox(height: 24),
                    if (succeeded)
                      SizedBox(
                        width: double.infinity,
                        child: LoomButton(
                            label: 'Continue', onPressed: _continue),
                      )
                    else if (!_testing)
                      Row(
                        children: [
                          Expanded(
                            child: LoomButton(
                                label: 'Try again', onPressed: _runTest),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: LoomButton(
                              label: 'Choose another',
                              variant: LoomButtonVariant.secondary,
                              onPressed: () =>
                                  context.go(Routes.onboardingAgent),
                            ),
                          ),
                        ],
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
