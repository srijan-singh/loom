import 'dart:convert';

import 'package:loom_ui/models/agent_config.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// Manages local persistence for app flags.
///
/// API keys and LLM connection data are stored exclusively in the backend;
/// the backend is the source of truth.  This service only persists
/// non-sensitive onboarding state.
class StorageService {
  static const _keyOnboardingDone = 'loom_onboarding_done';
  static const _keyAgent = 'loom_agent';
  // Legacy: type and path were stored under separate keys.
  static const _keyAgentType = 'loom_agent_type';
  static const _keyAgentPath = 'loom_agent_path';

  final SharedPreferences _prefs;

  StorageService(this._prefs);

  // ---------------------------------------------------------------------------
  // Onboarding flag (non-sensitive)
  // ---------------------------------------------------------------------------

  bool isOnboardingComplete() => _prefs.getBool(_keyOnboardingDone) ?? false;

  /// Onboarding finished *and* a coding agent is configured. A completed flag
  /// from before agent setup existed does not count, so those installs are
  /// sent through agent setup (existing LLM connections live in the backend
  /// and are untouched).
  bool isAgentSetupComplete() =>
      isOnboardingComplete() && loadAgentConfig() != null;

  Future<void> completeOnboarding() => _prefs.setBool(_keyOnboardingDone, true);

  Future<void> resetOnboarding() async {
    await _prefs.setBool(_keyOnboardingDone, false);
  }

  // ---------------------------------------------------------------------------
  // Selected coding agent (non-sensitive)
  // ---------------------------------------------------------------------------

  /// Loads the saved selection. Type and path live in one preference value so
  /// they can never be read as a mismatched pair; selections saved under the
  /// legacy separate keys are still honoured until the next save.
  AgentConfig? loadAgentConfig() {
    final combined = _prefs.getString(_keyAgent);
    if (combined != null) {
      try {
        final json = jsonDecode(combined);
        if (json is Map && json['type'] is String && json['path'] is String) {
          return AgentConfig(
              type: json['type'] as String, path: json['path'] as String);
        }
      } on FormatException {
        // Corrupt value: treat as no selection.
      }
      return null;
    }
    final type = _prefs.getString(_keyAgentType);
    final path = _prefs.getString(_keyAgentPath);
    if (type == null || path == null) return null;
    return AgentConfig(type: type, path: path);
  }

  /// Persists [config] in a single write. Returns `false` (leaving any
  /// previously saved selection in place) if the write fails.
  Future<bool> saveAgentConfig(AgentConfig config) async {
    final ok = await _prefs.setString(
        _keyAgent, jsonEncode({'type': config.type, 'path': config.path}));
    if (!ok) return false;
    // The combined value now takes precedence; drop the legacy keys.
    await _prefs.remove(_keyAgentType);
    await _prefs.remove(_keyAgentPath);
    return true;
  }
}
