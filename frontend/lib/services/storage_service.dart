import 'dart:convert';

import 'package:loom_ui/models/agent_config.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// Manages local persistence for app flags.
///
/// This service only persists non-sensitive onboarding state; the backend
/// is the source of truth for everything else.
class StorageService {
  static const _keyOnboardingDone = 'loom_onboarding_done';
  static const _keyAgent = 'loom_agent';

  final SharedPreferences _prefs;

  StorageService(this._prefs);

  // ---------------------------------------------------------------------------
  // Onboarding flag (non-sensitive)
  // ---------------------------------------------------------------------------

  bool isOnboardingComplete() => _prefs.getBool(_keyOnboardingDone) ?? false;

  /// Onboarding finished *and* a coding agent is configured. A completed flag
  /// without a saved agent does not count, so the user is sent through agent
  /// setup.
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
  /// they can never be read as a mismatched pair.
  AgentConfig? loadAgentConfig() {
    final combined = _prefs.getString(_keyAgent);
    if (combined == null) return null;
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

  /// Persists [config] in a single write. Returns `false` (leaving any
  /// previously saved selection in place) if the write fails.
  Future<bool> saveAgentConfig(AgentConfig config) {
    return _prefs.setString(
        _keyAgent, jsonEncode({'type': config.type, 'path': config.path}));
  }
}
