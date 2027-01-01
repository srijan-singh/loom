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

  final pruned = <int>[];

  @override
  Future<AgentStatus?> getAgentStatus() => onStatus();

  @override
  Future<Map<String, dynamic>> pruneSessions(int days) async {
    pruned.add(days);
    return {'deleted': 2, 'keptKnowledge': 3, 'keptSessions': 1, 'leftover': []};
  }
}

late _FakeApi _api;
late StorageService _storage;

Future<Widget> _app({
  AgentConfig? config,
  required Future<AgentStatus?> Function() onStatus,
}) async {
  SharedPreferences.setMockInitialValues({});
  final storage = _storage = StorageService(
    await SharedPreferences.getInstance(),
  );
  _api = _FakeApi(onStatus);
  if (config != null) await storage.saveAgentConfig(config);
  return ProviderScope(
    overrides: [
      storageServiceProvider.overrideWithValue(storage),
      apiClientProvider.overrideWithValue(_api),
    ],
    child: MaterialApp(
      theme: LoomTheme.light,
      home: const SettingsScreen(),
    ),
  );
}

void main() {
  group('SettingsScreen', () {
    testWidgets('session retention is saved and applied once confirmed',
        (tester) async {
      await tester.pumpWidget(await _app(onStatus: () async => null));
      await tester.pumpAndSettle();

      await tester.tap(find.byKey(const ValueKey('settings-retention')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('After 2 weeks').last);
      await tester.pumpAndSettle();
      expect(_storage.loadSessionRetentionDays(), isNull);
      expect(_api.pruned, isEmpty);

      await tester.tap(find.text('Delete'));
      await tester.pumpAndSettle();
      expect(_storage.loadSessionRetentionDays(), 14);
      expect(_api.pruned, [14]);
      expect(
        find.textContaining('Deleted 2 old sessions. 3 reports were kept'),
        findsOneWidget,
      );
    });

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
