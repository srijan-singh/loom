import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/agent_config.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/agent_detector.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/engine_process_service.dart';
import 'package:loom_ui/services/storage_service.dart';
import 'package:loom_ui/ui/screens/onboarding/agent_detection_screen.dart';
import 'package:loom_ui/ui/screens/onboarding/agent_test_screen.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _FakeDetector extends AgentDetector {
  final Map<String, DetectedAgent> installed;
  _FakeDetector(this.installed);

  @override
  Future<DetectedAgent?> detect(String binary) async => installed[binary];
}

class _FakeApi extends ApiClient {
  final Future<String> Function() onTest;
  _FakeApi(this.onTest) : super(EngineProcessService());

  @override
  Future<String> testAgent({
    required String agentType,
    required String agentPath,
  }) =>
      onTest();
}

Future<StorageService> _storage([Map<String, Object> initial = const {}]) async {
  SharedPreferences.setMockInitialValues(initial);
  return StorageService(await SharedPreferences.getInstance());
}

Widget _app(
  StorageService storage,
  List<Override> overrides, {
  String initial = Routes.onboardingAgent,
}) {
  final router = GoRouter(initialLocation: initial, routes: [
    GoRoute(
        path: Routes.onboardingAgent,
        builder: (_, __) => const AgentDetectionScreen()),
    GoRoute(
        path: Routes.onboardingAgentTest,
        builder: (_, __) => const AgentTestScreen()),
    GoRoute(
        path: Routes.dashboard,
        builder: (_, __) => const Scaffold(body: Text('dashboard'))),
  ]);
  return ProviderScope(
    overrides: [storageServiceProvider.overrideWithValue(storage), ...overrides],
    child: MaterialApp.router(theme: LoomTheme.light, routerConfig: router),
  );
}

void main() {
  group('AgentDetectionScreen', () {
    testWidgets('shows found/not-installed and persists selection on Connect',
        (tester) async {
      final storage = await _storage();
      final detector = _FakeDetector({
        'opencode': const DetectedAgent(
            path: '/usr/local/bin/opencode', version: 'opencode 1.2.3'),
      });
      await tester.pumpWidget(_app(storage, [
        agentDetectorProvider.overrideWithValue(detector),
        apiClientProvider.overrideWithValue(_FakeApi(() async => '1.2.3')),
      ]));
      await tester.pumpAndSettle();

      expect(find.text('Found opencode 1.2.3'), findsOneWidget);
      expect(find.text('Not installed'), findsNWidgets(2));

      await tester.tap(find.text('Connect'));
      await tester.pumpAndSettle();

      expect(storage.loadAgentConfig(),
          const AgentConfig(type: 'opencode', path: '/usr/local/bin/opencode'));
      expect(find.text('Agent connected'), findsOneWidget);
      expect(find.text('1.2.3'), findsOneWidget);
    });

    testWidgets('Connect is disabled when nothing is installed',
        (tester) async {
      final storage = await _storage();
      await tester.pumpWidget(_app(storage, [
        agentDetectorProvider.overrideWithValue(_FakeDetector({})),
      ]));
      await tester.pumpAndSettle();

      await tester.tap(find.text('Connect'));
      await tester.pumpAndSettle();
      expect(storage.loadAgentConfig(), isNull);
      expect(find.text('Choose your coding agent'), findsOneWidget);
    });

    testWidgets('Other: validates a manually entered path', (tester) async {
      tester.view.physicalSize = const Size(1000, 1400);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final storage = await _storage();
      final detector = _FakeDetector({
        '/opt/agent': const DetectedAgent(path: '/opt/agent', version: 'v9'),
      });
      await tester.pumpWidget(_app(storage, [
        agentDetectorProvider.overrideWithValue(detector),
        apiClientProvider.overrideWithValue(_FakeApi(() async => 'v9')),
      ]));
      await tester.pumpAndSettle();

      await tester.tap(find.byKey(const ValueKey('agent-row-other')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField), '/missing');
      await tester.pump(const Duration(milliseconds: 500));
      expect(find.text('Not found or not executable'), findsOneWidget);

      await tester.enterText(find.byType(TextField), '/opt/agent');
      await tester.pump(const Duration(milliseconds: 500));
      expect(find.text('Found v9'), findsOneWidget);

      await tester.tap(find.text('Connect'));
      await tester.pumpAndSettle();
      expect(storage.loadAgentConfig(),
          const AgentConfig(type: 'other', path: '/opt/agent'));
    });
  });

  group('AgentTestScreen', () {
    const saved = {
      'loom_agent_type': 'opencode',
      'loom_agent_path': '/usr/bin/opencode',
    };

    testWidgets('shows progress, then success; Continue completes onboarding',
        (tester) async {
      final storage = await _storage(saved);
      final completer = Completer<String>();
      await tester.pumpWidget(_app(
        storage,
        [apiClientProvider.overrideWithValue(_FakeApi(() => completer.future))],
        initial: Routes.onboardingAgentTest,
      ));
      await tester.pump();
      expect(find.byKey(const ValueKey('agent-test-progress')), findsOneWidget);

      completer.complete('opencode 1.2.3');
      await tester.pumpAndSettle();
      expect(find.text('Agent connected'), findsOneWidget);

      await tester.tap(find.text('Continue'));
      await tester.pumpAndSettle();
      expect(storage.isOnboardingComplete(), isTrue);
      expect(find.text('dashboard'), findsOneWidget);
    });

    testWidgets('shows error and retries', (tester) async {
      final storage = await _storage(saved);
      var calls = 0;
      await tester.pumpWidget(_app(
        storage,
        [
          apiClientProvider.overrideWithValue(_FakeApi(() async {
            if (++calls == 1) throw const AgentTestException('not logged in');
            return 'ok-version';
          })),
        ],
        initial: Routes.onboardingAgentTest,
      ));
      await tester.pumpAndSettle();
      expect(find.text('not logged in'), findsOneWidget);
      expect(storage.isOnboardingComplete(), isFalse);

      await tester.tap(find.text('Try again'));
      await tester.pumpAndSettle();
      expect(find.text('ok-version'), findsOneWidget);
    });

    testWidgets('Choose another returns to detection', (tester) async {
      final storage = await _storage(saved);
      await tester.pumpWidget(_app(
        storage,
        [
          apiClientProvider.overrideWithValue(
              _FakeApi(() async => throw const AgentTestException('boom'))),
          agentDetectorProvider.overrideWithValue(_FakeDetector({})),
        ],
        initial: Routes.onboardingAgentTest,
      ));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Choose another'));
      await tester.pumpAndSettle();
      expect(find.text('Choose your coding agent'), findsOneWidget);
    });
  });
}
