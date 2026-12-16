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

/// Marks the resolved-path line in probe output, so anything a login profile
/// prints beforehand cannot be mistaken for the path.
const _pathMarker = 'LOOM_AGENT_PATH=';

/// Marks the PATH line printed by [loginShellPath].
const _envPathMarker = 'LOOM_LOGIN_PATH=';

/// Shell used to load the user's login profile. zsh matters on macOS, where
/// `/bin/sh -l` does not read `~/.zprofile`.
String loginShell() {
  final shell = Platform.environment['SHELL'];
  if (shell != null && (shell.endsWith('/zsh') || shell.endsWith('/bash'))) {
    return shell;
  }
  return '/bin/sh';
}

/// Runs [executable] and throws [TimeoutException] if it has not exited, with
/// both output streams fully read, within [timeout]. Output is decoded with
/// [systemEncoding], like [Process.run]. On timeout (or any failure) the
/// process is killed, the output readers are cancelled, and on Windows the
/// whole process tree is killed.
Future<ProcessResult> runWithTimeout(
  String executable,
  List<String> arguments, {
  Duration timeout = const Duration(seconds: 10),
}) async {
  final process = await Process.start(executable, arguments,
      runInShell: Platform.isWindows);
  final subscriptions = <StreamSubscription<String>>[];
  Future<String> read(Stream<List<int>> stream) {
    final buffer = StringBuffer();
    final done = Completer<String>();
    subscriptions.add(stream.transform(systemEncoding.decoder).listen(
          buffer.write,
          onDone: () => done.complete(buffer.toString()),
          onError: done.completeError,
          cancelOnError: true,
        ));
    return done.future;
  }

  try {
    final results = await Future.wait<Object>([
      process.exitCode,
      read(process.stdout),
      read(process.stderr),
    ]).timeout(timeout);
    return ProcessResult(
        process.pid, results[0] as int, results[1], results[2]);
  } on Object {
    if (Platform.isWindows) {
      await Process.run('taskkill', ['/T', '/F', '/PID', '${process.pid}']);
    } else {
      process.kill(ProcessSignal.sigkill);
    }
    rethrow;
  } finally {
    for (final s in subscriptions) {
      unawaited(s.cancel());
    }
  }
}

/// PATH as seen by the user's login shell, or `null` if it cannot be read.
/// Lets processes spawned from a Finder-launched app find tools such as
/// `java`, `node` and `npx`.
Future<String?> loginShellPath() async {
  if (Platform.isWindows) return null;
  try {
    final result = await runWithTimeout(
        loginShell(), ['-lc', 'printf "\\n$_envPathMarker%s\\n" "\$PATH"']);
    if (result.exitCode != 0) return null;
    for (final line in result.stdout.toString().split('\n')) {
      if (line.startsWith(_envPathMarker)) {
        final path = line.substring(_envPathMarker.length).trim();
        return path.isEmpty ? null : path;
      }
    }
  } on TimeoutException {
    return null;
  } on ProcessException {
    return null;
  } on FormatException {
    return null;
  }
  return null;
}

/// Probes for an agent executable by running `<binary> --version`.
///
/// On macOS/Linux the probe runs through a login shell so that PATH entries
/// added by the user's profile are visible even when Loom is launched from
/// Finder / a desktop launcher (which only provides a minimal PATH).
class AgentDetector {
  final ProcessRunner _run;
  final bool _windows;
  final String? shell;

  AgentDetector({ProcessRunner? runner, bool? isWindows, this.shell})
      : _run = runner ?? runWithTimeout,
        _windows = isWindows ?? Platform.isWindows;

  /// Returns the detected agent, or `null` if [binary] cannot be found or
  /// does not answer `--version` successfully.
  Future<DetectedAgent?> detect(String binary) async {
    final trimmed = binary.trim();
    if (trimmed.isEmpty) return null;
    try {
      final ProcessResult result;
      if (_windows) {
        result = await _run(trimmed, ['--version']);
      } else {
        // $0 carries the binary so no quoting/injection is needed. `exec`
        // replaces the shell with the agent so a timeout kill reaches it.
        result = await _run(shell ?? loginShell(), [
          '-lc',
          'p=\$(command -v "\$0") || exit 1; '
              'printf "\\n$_pathMarker%s\\n" "\$p"; exec "\$p" --version',
          trimmed,
        ]);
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
      final i = lines.indexWhere((l) => l.startsWith(_pathMarker));
      if (i < 0 || i + 1 >= lines.length) return null;
      final path = lines[i].substring(_pathMarker.length).trim();
      if (path.isEmpty) return null;
      return DetectedAgent(path: path, version: lines[i + 1]);
    } on TimeoutException {
      return null;
    } on ProcessException {
      return null;
    } on FormatException {
      return null;
    }
  }
}
