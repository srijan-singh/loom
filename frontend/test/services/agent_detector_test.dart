import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/services/agent_detector.dart';

ProcessResult _result(int code, String out) => ProcessResult(0, code, out, '');

void main() {
  group('AgentDetector (unix)', () {
    test('returns resolved path and version line', () async {
      final detector = AgentDetector(
        isWindows: false,
        shell: '/bin/zsh',
        runner: (exe, args) async {
          expect(exe, '/bin/zsh');
          expect(args.last, 'opencode');
          return _result(
              0, 'LOOM_AGENT_PATH=/usr/local/bin/opencode\nopencode 1.2.3\n');
        },
      );
      final found = await detector.detect('opencode');
      expect(found?.path, '/usr/local/bin/opencode');
      expect(found?.version, 'opencode 1.2.3');
    });

    test('ignores login-profile output before the path marker', () async {
      final detector = AgentDetector(
        isWindows: false,
        runner: (_, __) async => _result(0,
            'Welcome back\n/not/the/agent\nLOOM_AGENT_PATH=/opt/claude\n1.0.0\n'),
      );
      final found = await detector.detect('claude');
      expect(found?.path, '/opt/claude');
      expect(found?.version, '1.0.0');
    });

    test('returns null when the path marker is missing', () async {
      final detector = AgentDetector(
        isWindows: false,
        runner: (_, __) async => _result(0, '/usr/bin/x\nx 1.0\n'),
      );
      expect(await detector.detect('x'), isNull);
    });

    test('returns null on non-zero exit', () async {
      final detector = AgentDetector(
        isWindows: false,
        runner: (_, __) async => _result(1, ''),
      );
      expect(await detector.detect('nope'), isNull);
    });

    test('returns null when the process cannot start', () async {
      final detector = AgentDetector(
        isWindows: false,
        runner: (_, __) async => throw const ProcessException('x', []),
      );
      expect(await detector.detect('nope'), isNull);
    });

    test('returns null for blank input without running anything', () async {
      final detector = AgentDetector(
        isWindows: false,
        runner: (_, __) async => fail('should not run'),
      );
      expect(await detector.detect('  '), isNull);
    });
  });

  group('AgentDetector (windows)', () {
    test('runs binary --version directly', () async {
      final detector = AgentDetector(
        isWindows: true,
        runner: (exe, args) async {
          expect(exe, 'claude');
          expect(args, ['--version']);
          return _result(0, '1.0.0\n');
        },
      );
      final found = await detector.detect('claude');
      expect(found?.path, 'claude');
      expect(found?.version, '1.0.0');
    });
  });
}
