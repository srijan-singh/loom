import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/agent_config.dart';
import 'package:loom_ui/services/storage_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  group('StorageService', () {
    late StorageService storageService;
    late SharedPreferences prefs;

    setUp(() async {
      SharedPreferences.setMockInitialValues({});
      prefs = await SharedPreferences.getInstance();
      storageService = StorageService(prefs);
    });

    test('agent config round-trips and is null by default', () async {
      expect(storageService.loadAgentConfig(), isNull);
      const config = AgentConfig(type: 'opencode', path: '/usr/bin/opencode');
      await storageService.saveAgentConfig(config);
      expect(storageService.loadAgentConfig(), config);
    });

    test('falls back to the legacy type/path pair when no combined value', () {
      SharedPreferences.setMockInitialValues({
        'loom_agent_type': 'opencode',
        'loom_agent_path': '/usr/bin/opencode',
      });
      return SharedPreferences.getInstance().then((p) {
        final s = StorageService(p);
        expect(s.loadAgentConfig(),
            const AgentConfig(type: 'opencode', path: '/usr/bin/opencode'));
      });
    });

    test('combined value wins over the legacy pair', () {
      SharedPreferences.setMockInitialValues({
        'loom_agent': '{"type":"opencode","path":"/opt/opencode"}',
        'loom_agent_type': 'opencode',
        'loom_agent_path': '/usr/bin/opencode',
      });
      return SharedPreferences.getInstance().then((p) {
        expect(StorageService(p).loadAgentConfig(),
            const AgentConfig(type: 'opencode', path: '/opt/opencode'));
      });
    });

    test('a saved agent other than OpenCode counts as no selection', () {
      SharedPreferences.setMockInitialValues({
        'loom_agent': '{"type":"codex","path":"/bin/codex"}',
      });
      return SharedPreferences.getInstance().then((p) {
        expect(StorageService(p).loadAgentConfig(), isNull);
        expect(StorageService(p).isAgentSetupComplete(), isFalse);
      });
    });

    test('a legacy selection of another agent counts as no selection', () {
      SharedPreferences.setMockInitialValues({
        'loom_agent_type': 'claude',
        'loom_agent_path': '/bin/claude',
      });
      return SharedPreferences.getInstance().then((p) {
        expect(StorageService(p).loadAgentConfig(), isNull);
      });
    });

    test('isOnboardingComplete returns false by default', () {
      expect(storageService.isOnboardingComplete(), isFalse);
    });

    test('completeOnboarding sets the flag to true', () async {
      await storageService.completeOnboarding();
      expect(storageService.isOnboardingComplete(), isTrue);
    });

    test('resetOnboarding clears the onboarding flag', () async {
      await storageService.completeOnboarding();
      expect(storageService.isOnboardingComplete(), isTrue);

      await storageService.resetOnboarding();
      expect(storageService.isOnboardingComplete(), isFalse);
    });

    test('manages onboarding lifecycle: false -> complete -> reset -> false',
        () async {
      expect(storageService.isOnboardingComplete(), isFalse);

      await storageService.completeOnboarding();
      expect(storageService.isOnboardingComplete(), isTrue);

      await storageService.resetOnboarding();
      expect(storageService.isOnboardingComplete(), isFalse);
    });
  });
}
