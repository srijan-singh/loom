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
  static const _keyRepoRoot = 'loom_repo_root';
  static const _keySessionRetentionDays = 'loom_session_retention_days';
  // Legacy pair written before the combined value; read only as a fallback.
  static const _keyLegacyAgentType = 'loom_agent_type';
  static const _keyLegacyAgentPath = 'loom_agent_path';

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
  /// they can never be read as a mismatched pair. The combined value is
  /// authoritative; the legacy type/path pair is used only when it is absent.
  ///
  /// Loom V1 supports OpenCode only (D-016), so a selection of any other agent
  /// saved by an earlier version counts as no selection and sends the user back
  /// through agent setup; the engine would refuse to start with it.
  AgentConfig? loadAgentConfig() {
    final combined = _prefs.getString(_keyAgent);
    if (combined == null) {
      final type = _prefs.getString(_keyLegacyAgentType);
      final path = _prefs.getString(_keyLegacyAgentPath);
      if (type != 'opencode' || path == null) return null;
      return AgentConfig(type: 'opencode', path: path);
    }
    try {
      final json = jsonDecode(combined);
      if (json is Map &&
          json['type'] == 'opencode' &&
          json['path'] is String) {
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

  // ---------------------------------------------------------------------------
  // Selected git repository (non-sensitive)
  // ---------------------------------------------------------------------------

  /// The repository agent nodes work in, or `null` if none was chosen.
  String? loadRepoRoot() => _prefs.getString(_keyRepoRoot);

  Future<bool> saveRepoRoot(String path) => _prefs.setString(_keyRepoRoot, path);

  // ---------------------------------------------------------------------------
  // Session retention
  // ---------------------------------------------------------------------------

  /// Sessions older than this many days are deleted; `null` keeps them forever.
  int? loadSessionRetentionDays() => _prefs.getInt(_keySessionRetentionDays);

  Future<bool> saveSessionRetentionDays(int? days) => days == null
      ? _prefs.remove(_keySessionRetentionDays)
      : _prefs.setInt(_keySessionRetentionDays, days);
}
