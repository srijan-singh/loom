import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_riverpod/misc.dart' show Override;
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
  final Future<AgentStatus?> Function() onStatus;
  _FakeApi(this.onStatus) : super(EngineProcessService());

  @override
  Future<AgentStatus?> getAgentStatus() => onStatus();
}

class _FakeEngine extends EngineProcessService {
  final List<({AgentConfig agent, bool verifyAgent})> restarts = [];
  Object? restartError;

  @override
  Future<void> restart(
      {required AgentConfig agent, bool verifyAgent = false}) async {
    restarts.add((agent: agent, verifyAgent: verifyAgent));
    if (restartError != null) throw restartError!;
  }
}

const _connected =
    AgentStatus(AgentConnectionState.connected, version: 'OpenCode 1.2.3');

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
        builder: (_, _) => const AgentDetectionScreen()),
    GoRoute(
        path: Routes.onboardingAgentTest,
        builder: (_, _) => const AgentTestScreen()),
    GoRoute(
        path: Routes.dashboard,
        builder: (_, _) => const Scaffold(body: Text('dashboard'))),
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
      final engine = _FakeEngine();
      await tester.pumpWidget(_app(storage, [
        agentDetectorProvider.overrideWithValue(detector),
        engineProcessServiceProvider.overrideWithValue(engine),
        apiClientProvider
            .overrideWithValue(_FakeApi(() async => _connected)),
      ]));
      await tester.pumpAndSettle();

      expect(find.text('Found opencode 1.2.3'), findsOneWidget);
      expect(find.text('Not installed'), findsNothing);
      expect(find.byKey(const ValueKey('agent-row-claude')), findsNothing);
      expect(find.byKey(const ValueKey('agent-row-codex')), findsNothing);

      await tester.tap(find.text('Connect'));
      await tester.pumpAndSettle();

      const config =
          AgentConfig(type: 'opencode', path: '/usr/local/bin/opencode');
      expect(storage.loadAgentConfig(), config);
      expect(engine.restarts.single, (agent: config, verifyAgent: true));
      expect(find.text('Agent connected'), findsOneWidget);
      expect(find.text('OpenCode 1.2.3'), findsOneWidget);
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

    testWidgets('Other: validates a manually entered OpenCode path',
        (tester) async {
      tester.view.physicalSize = const Size(1000, 1400);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final storage = await _storage();
      final detector = _FakeDetector({
        '/opt/agent': const DetectedAgent(path: '/opt/agent', version: 'v9'),
        '/opt/opencode':
            const DetectedAgent(path: '/opt/opencode', version: 'v9'),
      });
      await tester.pumpWidget(_app(storage, [
        agentDetectorProvider.overrideWithValue(detector),
        engineProcessServiceProvider.overrideWithValue(_FakeEngine()),
        apiClientProvider
            .overrideWithValue(_FakeApi(() async => _connected)),
      ]));
      await tester.pumpAndSettle();

      await tester.tap(find.byKey(const ValueKey('agent-row-other')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField), '/missing');
      await tester.pump(const Duration(milliseconds: 500));
      expect(find.text('Not found or not executable'), findsOneWidget);

      // An executable that is not OpenCode is found but refused.
      await tester.enterText(find.byType(TextField), '/opt/agent');
      await tester.pump(const Duration(milliseconds: 500));
      expect(find.text('Loom supports OpenCode only'), findsOneWidget);
      await tester.tap(find.text('Connect'));
      await tester.pumpAndSettle();
      expect(storage.loadAgentConfig(), isNull);

      await tester.enterText(find.byType(TextField), '/opt/opencode');
      await tester.pump(const Duration(milliseconds: 500));
      expect(find.text('Found v9'), findsOneWidget);

      await tester.tap(find.text('Connect'));
      await tester.pumpAndSettle();
      expect(storage.loadAgentConfig(),
          const AgentConfig(type: 'opencode', path: '/opt/opencode'));
    });

    testWidgets(
        'replacing a rejected agent must pass the test before onboarding is '
        'complete (production router)', (tester) async {
      final storage = await _storage({
        'loom_onboarding_done': true,
        'loom_agent': '{"type":"codex","path":"/usr/bin/codex"}',
      });
      expect(storage.isAgentSetupComplete(), isFalse);
      final container = ProviderContainer(overrides: [
        storageServiceProvider.overrideWithValue(storage),
        agentDetectorProvider.overrideWithValue(_FakeDetector({
          'opencode':
              const DetectedAgent(path: '/usr/bin/opencode', version: 'v1'),
        })),
        engineProcessServiceProvider.overrideWithValue(_FakeEngine()),
        apiClientProvider.overrideWithValue(_FakeApi(() async => _connected)),
      ]);
      addTearDown(container.dispose);
      final router = container.read(routerProvider);
      await tester.pumpWidget(UncontrolledProviderScope(
        container: container,
        child: MaterialApp.router(theme: LoomTheme.light, routerConfig: router),
      ));
      router.go(Routes.onboardingAgent);
      await tester.pumpAndSettle();

      await tester.tap(find.text('Connect'));
      await tester.pumpAndSettle();

      expect(find.text('Agent connected'), findsOneWidget);
      expect(storage.isOnboardingComplete(), isFalse);
    });
  });

  group('AgentTestScreen', () {
    const saved = {
      'loom_agent': '{"type":"opencode","path":"/usr/bin/opencode"}',
    };

    testWidgets(
        'restarts the engine, shows progress while connecting, then success; '
        'Continue completes onboarding', (tester) async {
      final storage = await _storage(saved);
      final engine = _FakeEngine();
      final completer = Completer<AgentStatus?>();
      await tester.pumpWidget(_app(
        storage,
        [
          engineProcessServiceProvider.overrideWithValue(engine),
          apiClientProvider
              .overrideWithValue(_FakeApi(() => completer.future)),
        ],
        initial: Routes.onboardingAgentTest,
      ));
      await tester.pump();
      expect(find.byKey(const ValueKey('agent-test-progress')), findsOneWidget);
      expect(engine.restarts.single, (
        agent: const AgentConfig(type: 'opencode', path: '/usr/bin/opencode'),
        verifyAgent: true,
      ));

      completer.complete(_connected);
      await tester.pumpAndSettle();
      expect(find.text('Agent connected'), findsOneWidget);

      await tester.tap(find.text('Continue'));
      await tester.pumpAndSettle();
      expect(storage.isOnboardingComplete(), isTrue);
      expect(find.text('dashboard'), findsOneWidget);
    });

    testWidgets('keeps polling while connecting', (tester) async {
      final storage = await _storage(saved);
      var calls = 0;
      await tester.pumpWidget(_app(
        storage,
        [
          engineProcessServiceProvider.overrideWithValue(_FakeEngine()),
          apiClientProvider.overrideWithValue(_FakeApi(() async =>
              ++calls < 3
                  ? const AgentStatus(AgentConnectionState.connecting)
                  : _connected)),
        ],
        initial: Routes.onboardingAgentTest,
      ));
      await tester.pump();
      expect(find.byKey(const ValueKey('agent-test-progress')), findsOneWidget);
      await tester.pump(const Duration(seconds: 1));
      await tester.pump(const Duration(seconds: 1));
      await tester.pumpAndSettle();
      expect(calls, 3);
      expect(find.text('Agent connected'), findsOneWidget);
    });

    testWidgets('shows the failure and retries', (tester) async {
      final storage = await _storage(saved);
      final engine = _FakeEngine();
      var calls = 0;
      await tester.pumpWidget(_app(
        storage,
        [
          engineProcessServiceProvider.overrideWithValue(engine),
          apiClientProvider.overrideWithValue(_FakeApi(() async =>
              ++calls == 1
                  ? const AgentStatus(AgentConnectionState.failed,
                      error: 'not logged in')
                  : _connected)),
        ],
        initial: Routes.onboardingAgentTest,
      ));
      await tester.pumpAndSettle();
      expect(find.text('not logged in'), findsOneWidget);
      expect(storage.isOnboardingComplete(), isFalse);

      await tester.tap(find.text('Try again'));
      await tester.pumpAndSettle();
      expect(engine.restarts, hasLength(2));
      expect(find.text('OpenCode 1.2.3'), findsOneWidget);
    });

    testWidgets('shows an error when the engine cannot be restarted',
        (tester) async {
      final storage = await _storage(saved);
      final engine = _FakeEngine()..restartError = StateError('no jar');
      await tester.pumpWidget(_app(
        storage,
        [
          engineProcessServiceProvider.overrideWithValue(engine),
          apiClientProvider.overrideWithValue(_FakeApi(() async => _connected)),
        ],
        initial: Routes.onboardingAgentTest,
      ));
      await tester.pumpAndSettle();
      expect(find.textContaining('Could not restart the Loom engine'),
          findsOneWidget);
    });

    testWidgets('reports when the engine started no agent', (tester) async {
      final storage = await _storage(saved);
      await tester.pumpWidget(_app(
        storage,
        [
          engineProcessServiceProvider.overrideWithValue(_FakeEngine()),
          apiClientProvider.overrideWithValue(_FakeApi(() async => null)),
        ],
        initial: Routes.onboardingAgentTest,
      ));
      await tester.pumpAndSettle();
      expect(find.text('The engine did not start an agent.'), findsOneWidget);
    });

    testWidgets('Choose another returns to detection', (tester) async {
      final storage = await _storage(saved);
      await tester.pumpWidget(_app(
        storage,
        [
          engineProcessServiceProvider.overrideWithValue(_FakeEngine()),
          apiClientProvider.overrideWithValue(_FakeApi(() async =>
              const AgentStatus(AgentConnectionState.failed, error: 'boom'))),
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
