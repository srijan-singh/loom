import 'package:loom_ui/models/agent_config.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// Manages local persistence for app flags.
///
/// API keys and LLM connection data are stored exclusively in the backend;
/// the backend is the source of truth.  This service only persists
/// non-sensitive onboarding state.
class StorageService {
  static const _keyOnboardingDone = 'loom_onboarding_done';
  static const _keyAgentType = 'loom_agent_type';
  static const _keyAgentPath = 'loom_agent_path';

  final SharedPreferences _prefs;

  StorageService(this._prefs);

  // ---------------------------------------------------------------------------
  // Onboarding flag (non-sensitive)
  // ---------------------------------------------------------------------------

  bool isOnboardingComplete() => _prefs.getBool(_keyOnboardingDone) ?? false;

  Future<void> completeOnboarding() => _prefs.setBool(_keyOnboardingDone, true);

  Future<void> resetOnboarding() async {
    await _prefs.setBool(_keyOnboardingDone, false);
  }

  // ---------------------------------------------------------------------------
  // Selected coding agent (non-sensitive)
  // ---------------------------------------------------------------------------

  AgentConfig? loadAgentConfig() {
    final type = _prefs.getString(_keyAgentType);
    final path = _prefs.getString(_keyAgentPath);
    if (type == null || path == null) return null;
    return AgentConfig(type: type, path: path);
  }

  /// Persists [config]. Returns `false` (leaving any previously saved
  /// selection in place) if either write fails.
  Future<bool> saveAgentConfig(AgentConfig config) async {
    final previous = loadAgentConfig();
    final ok = await _prefs.setString(_keyAgentType, config.type) &&
        await _prefs.setString(_keyAgentPath, config.path);
    if (ok) return true;
    if (previous == null) {
      await _prefs.remove(_keyAgentType);
      await _prefs.remove(_keyAgentPath);
    } else {
      await _prefs.setString(_keyAgentType, previous.type);
      await _prefs.setString(_keyAgentPath, previous.path);
    }
    return false;
  }
}
