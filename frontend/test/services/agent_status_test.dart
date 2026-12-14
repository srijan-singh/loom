import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/services/api_client.dart';

void main() {
  group('AgentStatus.fromJson', () {
    test('connected carries the version', () {
      final s = AgentStatus.fromJson({'state': 'connected', 'version': 'v1'});
      expect(s.state, AgentConnectionState.connected);
      expect(s.version, 'v1');
      expect(s.error, isNull);
    });

    test('failed carries the error', () {
      final s = AgentStatus.fromJson({'state': 'failed', 'error': 'boom'});
      expect(s.state, AgentConnectionState.failed);
      expect(s.error, 'boom');
    });

    test('anything else is connecting', () {
      expect(AgentStatus.fromJson({'state': 'connecting'}).state,
          AgentConnectionState.connecting);
      expect(AgentStatus.fromJson({}).state, AgentConnectionState.connecting);
    });
  });
}
