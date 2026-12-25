import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:loom_ui/models/agent_config.dart';
import 'package:loom_ui/services/agent_detector.dart';

/// Manages the Java engine subprocess lifecycle.
///
/// Launches the JAR, parses LOOM_PORT and LOOM_TOKEN from the process stdout,
/// and tees all stdout + stderr to a rolling log file so the engine is
/// debuggable even when Flutter owns the process.
///
/// Log file location: `$TMPDIR/loom-engine.log`
class EngineProcessService {
  static const _startupTimeout = Duration(seconds: 30);

  Process? _process;

  /// A process that [dispose] has signalled but whose exit is not yet
  /// confirmed. No new engine is launched until it has exited.
  Process? _stopping;
  String? _port;
  String? _token;
  String? _logPath;
  String? _jarPath;
  String? _repoRoot;
  bool _startFailed = false;
  Future<void> _queue = Future.value();

  String? get port => _port;
  String? get token => _token;

  /// True after [recordStartFailure] is called, indicating [start] threw.
  /// [engineStateProvider] uses this to emit [EngineState.unreachable] instead
  /// of staying in [EngineState.starting] when no port is ever announced.
  bool get startFailed => _startFailed;

  /// Called by main.dart when [start] rejects so the engine state provider can
  /// surface [EngineState.unreachable] rather than remaining in starting.
  void recordStartFailure() => _startFailed = true;

  /// Absolute path of the engine log file, available once [start] has been called.
  String? get logPath => _logPath;

  bool get isRunning => _process != null;

  /// Resolves [jarPath] to an absolute path.
  ///
  /// If [jarPath] is already absolute, it is returned as-is.
  /// If relative, it is resolved against the directory containing the running
  /// Dart executable — which for a built macOS app is inside the .app bundle,
  /// but for `flutter run` debug builds is the project's `macos/` directory.
  /// That makes `../../backend/loom/build/libs/loom-engine.jar` work from
  /// the repo without any `--dart-define`.
  static String resolveJarPath(String jarPath) {
    if (File(jarPath).isAbsolute) return jarPath;
    // Platform.resolvedExecutable is e.g.:
    //   debug:   .../frontend/build/macos/Build/Products/Debug/loom_ui.app/…/loom_ui
    //   release: /Applications/Loom.app/Contents/MacOS/loom_ui
    final execDir = File(Platform.resolvedExecutable).parent.path;
    return Uri.directory(execDir).resolve(jarPath).toFilePath();
  }

  /// Starts the engine from [jarPath] (absolute or relative — see [resolveJarPath]).
  ///
  /// Resolves once LOOM_PORT and LOOM_TOKEN have been read from stdout.
  /// All stdout and stderr lines are written to [logPath] in real time.
  ///
  /// When [agent] is given, it is passed to the engine as `--agent-type` and
  /// `--agent-path`; [verifyAgent] adds `--verify-agent`, which makes the engine
  /// require a real model answer from the agent before reporting it connected.
  ///
  /// [repoRoot] is the git repository agent nodes work in; it is passed as
  /// `LOOM_REPO_ROOT`. Without one, agent nodes cannot run.
  Future<void> start(
    String jarPath, {
    AgentConfig? agent,
    bool verifyAgent = false,
    String? repoRoot,
  }) =>
      _serialize(() => _start(jarPath,
          agent: agent, verifyAgent: verifyAgent, repoRoot: repoRoot));

  /// Chains [op] after any start/restart already in flight, so launches never
  /// overlap and a superseded launch cannot publish its port/token late.
  Future<void> _serialize(Future<void> Function() op) {
    final run = _queue.then((_) => op());
    _queue = run.then((_) {}, onError: (_) {});
    return run;
  }

  Future<void> _start(
    String jarPath, {
    AgentConfig? agent,
    bool verifyAgent = false,
    String? repoRoot,
  }) async {
    if (_process != null) return;
    await _awaitStopped();
    _jarPath = jarPath;
    _repoRoot = repoRoot;

    final resolved = resolveJarPath(jarPath);

    final logFile = await _openLogFile();
    _logPath = logFile.path;

    if (!File(resolved).existsSync()) {
      _writeLog(logFile, '[EngineProcessService] JAR not found at: $resolved\n');
      throw FileSystemException('JAR not found', resolved);
    }

    // A Finder-launched app has a minimal PATH; the agent adapters (npx/node)
    // and java live in directories added by the user's login profile.
    final loginPath = agent == null ? null : await loginShellPath();

    // A Finder-launched app's working directory is `/`, so the engine's
    // default `./loom.db` is unwritable. Keep its state under ~/.loom, which
    // is also where the engine puts worker worktrees.
    final home =
        Platform.environment['HOME'] ?? Platform.environment['USERPROFILE'];
    if (home == null) {
      throw StateError('Cannot find the home directory (HOME / USERPROFILE).');
    }
    final loomDir = Directory('$home/.loom')..createSync(recursive: true);
    // The engine runs in ~/.loom, so a relative override is resolved here,
    // against the directory the user launched from.
    final dbOverride = Platform.environment['LOOM_DB_PATH'];
    final dbPath = dbOverride == null
        ? '${loomDir.path}/loom.db'
        : (File(dbOverride).isAbsolute
            ? dbOverride
            : '${Directory.current.path}/$dbOverride');
    // Earlier versions kept the database in the launch directory.
    if (dbOverride == null) {
      _importOldDatabase(File('${Directory.current.path}/loom.db'), dbPath);
    }
    // A fixed port would collide with a second instance; the engine announces
    // whichever port it was given. An explicit LOOM_PORT is left alone.
    final port = Platform.environment.containsKey('LOOM_PORT')
        ? null
        : await _freePort();
    _process = await Process.start(
      'java',
      [
        '-jar',
        resolved,
        if (agent != null) ...['--agent-type', agent.type, '--agent-path', agent.path],
        if (agent != null && verifyAgent) '--verify-agent',
      ],
      workingDirectory: loomDir.path,
      environment: {
        'PATH': ?loginPath,
        'LOOM_PORT': ?port?.toString(),
        'LOOM_DB_PATH': dbPath,
        // The engine now starts in ~/.loom, so the launch directory it used to
        // fall back on has to be passed on explicitly.
        'LOOM_REPO_ROOT': repoRoot ??
            Platform.environment['LOOM_REPO_ROOT'] ??
            Directory.current.path,
      },
    );

    final portCompleter = Completer<String>();
    final tokenCompleter = Completer<String>();

    // Tee stdout: parse protocol lines AND write everything to the log file.
    // LineSplitter is applied after decoding so LOOM_PORT/LOOM_TOKEN lines that
    // span two chunks are still recognised correctly.
    _process!.stdout
        .transform(const SystemEncoding().decoder)
        .transform(const LineSplitter())
        .listen((line) {
      final trimmed = line.trim();
      if (trimmed.startsWith('LOOM_PORT=') && !portCompleter.isCompleted) {
        _writeLog(logFile, '$line\n');
        portCompleter.complete(trimmed.substring('LOOM_PORT='.length));
      } else if (trimmed.startsWith('LOOM_TOKEN=') &&
          !tokenCompleter.isCompleted) {
        // Redact token value in the log file; preserve the original for the
        // in-memory completer.
        _writeLog(logFile, 'LOOM_TOKEN=<redacted>\n');
        tokenCompleter.complete(trimmed.substring('LOOM_TOKEN='.length));
      } else {
        _writeLog(logFile, '$line\n');
      }
    });

    // Tee stderr to the same log file (Javalin/SLF4J logs go here).
    _process!.stderr
        .transform(const SystemEncoding().decoder)
        .listen((chunk) => _writeLog(logFile, chunk));

    _port = await portCompleter.future.timeout(
      _startupTimeout,
      onTimeout: () => throw TimeoutException(
          'Engine did not announce LOOM_PORT within ${_startupTimeout.inSeconds}s. '
          'Check $logPath for details.'),
    );
    _token = await tokenCompleter.future.timeout(
      _startupTimeout,
      onTimeout: () => throw TimeoutException(
          'Engine did not announce LOOM_TOKEN within ${_startupTimeout.inSeconds}s. '
          'Check $logPath for details.'),
    );
  }

  /// Copies the database [oldDb] left in the launch directory to [dbPath] when
  /// there is none there yet. SQLite makes the copy, so changes still in the
  /// write-ahead log are included and a database in use stays consistent; the
  /// copy goes to a temporary file that is renamed into place only once it is
  /// complete. A lock file keeps two launchers from importing at once. [oldDb]
  /// is never modified; if the import fails the launch fails, rather than
  /// opening an empty history beside it.
  void _importOldDatabase(File oldDb, String dbPath) {
    if (!oldDb.existsSync() || File(dbPath).existsSync()) return;
    final lock = File('$dbPath.import-lock').openSync(mode: FileMode.write);
    try {
      lock.lockSync(FileLock.blockingExclusive);
      if (File(dbPath).existsSync()) return; // another launcher imported it
      final tmp = File('$dbPath.importing');
      if (tmp.existsSync()) tmp.deleteSync(); // left by an interrupted import
      try {
        final result = Process.runSync('sqlite3', [
          oldDb.path,
          '.timeout 10000',
          ".backup '${tmp.path.replaceAll("'", "''")}'",
        ]);
        if (result.exitCode != 0 || !tmp.existsSync()) {
          throw StateError(
              'Could not copy the database ${oldDb.path} to $dbPath '
              '(sqlite3 exit ${result.exitCode}): ${result.stderr}. '
              'The original is untouched; copy it there yourself or set '
              'LOOM_DB_PATH.');
        }
        tmp.renameSync(dbPath);
      } finally {
        if (tmp.existsSync()) tmp.deleteSync();
      }
    } finally {
      lock.unlockSync();
      lock.closeSync();
    }
  }

  /// Stops the running engine and starts it again with [agent], so that the
  /// engine initializes its agent connection. Port and token change.
  Future<void> restart({required AgentConfig agent, bool verifyAgent = false}) =>
      _serialize(() async {
        final jarPath = _jarPath;
        if (jarPath == null) {
          throw StateError('Engine was never started');
        }
        dispose();
        await _start(jarPath,
            agent: agent, verifyAgent: verifyAgent, repoRoot: _repoRoot);
      });

  /// Waits for the process being stopped by [dispose] to exit, killing it if
  /// needed. The handle is kept until the exit is confirmed, so a failed
  /// attempt can be retried.
  Future<void> _awaitStopped() async {
    final old = _stopping;
    if (old == null) return;
    if (!await _exited(old, const Duration(seconds: 10))) {
      old.kill(ProcessSignal.sigkill);
      if (!await _exited(old, const Duration(seconds: 5))) {
        throw StateError('The previous engine did not exit.');
      }
    }
    if (identical(_stopping, old)) _stopping = null;
  }

  /// A port nothing is listening on right now: bind port 0, read it, release it.
  Future<int> _freePort() async {
    final socket = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    final port = socket.port;
    await socket.close();
    return port;
  }

  Future<bool> _exited(Process process, Duration timeout) => process.exitCode
      .then((_) => true)
      .timeout(timeout, onTimeout: () => false);

  void dispose() {
    final process = _process;
    if (process != null) {
      _stopping = process;
      process.kill();
      process.exitCode.then((_) {
        if (identical(_stopping, process)) _stopping = null;
      });
    }
    _process = null;
    _port = null;
    _token = null;
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  /// Opens (and truncates) the log file, writing a startup header.
  Future<File> _openLogFile() async {
    final tmpDir = _tmpDir();
    final file = File('$tmpDir/loom-engine.log');
    // Truncate on every launch so the file doesn't grow unboundedly.
    await file.writeAsString(
      '=== Loom engine started at ${DateTime.now().toIso8601String()} ===\n',
      mode: FileMode.write,
      flush: true,
    );
    return file;
  }

  void _writeLog(File file, String chunk) {
    // Fire-and-forget append — log loss on crash is acceptable.
    file
        .writeAsString(chunk, mode: FileMode.append, flush: false)
        .catchError((_) => file); // return file to satisfy Future<File> type
  }

  String _tmpDir() {
    // macOS sets TMPDIR to a per-user temp directory.
    final env = Platform.environment['TMPDIR'];
    if (env != null && env.isNotEmpty) return env.trimRight().replaceAll(RegExp(r'/$'), '');
    if (Platform.isMacOS || Platform.isLinux) return '/tmp';
    if (Platform.isWindows) {
      return Platform.environment['TEMP'] ??
          Platform.environment['TMP'] ??
          'C:\\Windows\\Temp';
    }
    return '/tmp';
  }
}
