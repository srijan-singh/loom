import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/agent_config.dart';
import 'package:loom_ui/providers/agent_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/engine_process_service.dart';
import 'package:loom_ui/services/storage_service.dart';
import 'package:loom_ui/ui/screens/settings_screen.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _FakeApi extends ApiClient {
  final Future<AgentStatus?> Function() onStatus;
  _FakeApi(this.onStatus) : super(EngineProcessService());

  @override
  Future<AgentStatus?> getAgentStatus() => onStatus();
}

Future<Widget> _app({
  AgentConfig? config,
  required Future<AgentStatus?> Function() onStatus,
}) async {
  SharedPreferences.setMockInitialValues({});
  final storage = StorageService(await SharedPreferences.getInstance());
  if (config != null) await storage.saveAgentConfig(config);
  return ProviderScope(
    overrides: [
      storageServiceProvider.overrideWithValue(storage),
      apiClientProvider.overrideWithValue(_FakeApi(onStatus)),
    ],
    child: MaterialApp(
      theme: LoomTheme.light,
      home: const SettingsScreen(),
    ),
  );
}

void main() {
  group('SettingsScreen', () {
    testWidgets('shows the configured agent and its connected status',
        (tester) async {
      await tester.pumpWidget(await _app(
        config: const AgentConfig(type: 'opencode', path: '/bin/opencode'),
        onStatus: () async => const AgentStatus(
            AgentConnectionState.connected,
            version: 'OpenCode 1.2.3'),
      ));
      await tester.pumpAndSettle();

      expect(find.text('Coding agent'), findsOneWidget);
      expect(find.text('OpenCode'), findsOneWidget);
      expect(find.text('/bin/opencode'), findsOneWidget);
      expect(find.text('Connected · OpenCode 1.2.3'), findsOneWidget);
    });

    testWidgets('shows the failure reason when the agent failed to connect',
        (tester) async {
      await tester.pumpWidget(await _app(
        config: const AgentConfig(type: 'opencode', path: '/opt/opencode'),
        onStatus: () async =>
            const AgentStatus(AgentConnectionState.failed, error: 'boom'),
      ));
      await tester.pumpAndSettle();

      expect(find.text('OpenCode'), findsOneWidget);
      expect(find.text('Connection failed: boom'), findsOneWidget);
    });

    testWidgets('shows an error when the status request fails',
        (tester) async {
      await tester.pumpWidget(await _app(
        config: const AgentConfig(type: 'opencode', path: '/bin/opencode'),
        onStatus: () async => throw Exception('down'),
      ));
      await tester.pumpAndSettle();

      expect(find.textContaining('Status unavailable'), findsOneWidget);
    });

    testWidgets('refreshes the status while mounted', (tester) async {
      var calls = 0;
      await tester.pumpWidget(await _app(
        config: const AgentConfig(type: 'opencode', path: '/bin/opencode'),
        onStatus: () async => calls++ == 0
            ? const AgentStatus(AgentConnectionState.connecting)
            : const AgentStatus(AgentConnectionState.connected,
                version: 'OpenCode 1.2.3'),
      ));
      await tester.pumpAndSettle();
      expect(find.text('Connecting…'), findsOneWidget);

      await tester.pump(agentStatusPollInterval);
      await tester.pumpAndSettle();

      expect(find.text('Connected · OpenCode 1.2.3'), findsOneWidget);
    });

    testWidgets('shows an empty state when no agent is configured',
        (tester) async {
      await tester.pumpWidget(await _app(
        onStatus: () async => null,
      ));
      await tester.pumpAndSettle();

      expect(find.byKey(const ValueKey('settings-empty-state')),
          findsOneWidget);
      expect(find.byKey(const ValueKey('settings-agent-card')), findsNothing);
    });
  });
}
