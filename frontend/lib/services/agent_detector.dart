import 'dart:async';
import 'dart:io';

/// A coding agent Loom knows how to look for on the user's machine.
class KnownAgent {
  final String id;
  final String label;
  final String binary;

  const KnownAgent(this.id, this.label, this.binary);
}

const knownAgents = [
  KnownAgent('opencode', 'OpenCode', 'opencode'),
  KnownAgent('claude', 'Claude Code', 'claude'),
  KnownAgent('codex', 'Codex', 'codex'),
];

/// Id used for the "Other" (manually entered path) option.
const otherAgentId = 'other';

/// Result of a successful probe.
class DetectedAgent {
  /// Resolved path of the executable.
  final String path;

  /// First line printed by `<agent> --version`.
  final String version;

  const DetectedAgent({required this.path, required this.version});
}

typedef ProcessRunner = Future<ProcessResult> Function(
    String executable, List<String> arguments);

/// Probes for an agent executable by running `<binary> --version`.
///
/// On macOS/Linux the probe runs through a login shell so that PATH entries
/// added by the user's profile are visible even when Loom is launched from
/// Finder / a desktop launcher (which only provides a minimal PATH).
class AgentDetector {
  static const _timeout = Duration(seconds: 10);

  final ProcessRunner _run;
  final bool _windows;

  AgentDetector({ProcessRunner? runner, bool? isWindows})
      : _run = runner ?? ((exe, args) => Process.run(exe, args, runInShell: Platform.isWindows)),
        _windows = isWindows ?? Platform.isWindows;

  /// Returns the detected agent, or `null` if [binary] cannot be found or
  /// does not answer `--version` successfully.
  Future<DetectedAgent?> detect(String binary) async {
    final trimmed = binary.trim();
    if (trimmed.isEmpty) return null;
    try {
      final ProcessResult result;
      if (_windows) {
        result = await _run(trimmed, ['--version']).timeout(_timeout);
      } else {
        // $0 carries the binary so no quoting/injection is needed.
        result = await _run('/bin/sh', [
          '-lc',
          'p=\$(command -v "\$0") || exit 1; echo "\$p"; "\$p" --version',
          trimmed,
        ]).timeout(_timeout);
      }
      if (result.exitCode != 0) return null;
      final lines = result.stdout
          .toString()
          .split('\n')
          .map((l) => l.trim())
          .where((l) => l.isNotEmpty)
          .toList();
      if (_windows) {
        return lines.isEmpty
            ? null
            : DetectedAgent(path: trimmed, version: lines.first);
      }
      if (lines.length < 2) return null;
      return DetectedAgent(path: lines[0], version: lines[1]);
    } on TimeoutException {
      return null;
    } on ProcessException {
      return null;
    }
  }
}
