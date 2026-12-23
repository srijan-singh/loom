import 'dart:async';

import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/engine_process_service.dart';
import 'package:loom_ui/services/sse_service.dart';
import 'package:loom_ui/ui/components/permission_prompt.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class _FakeSse extends SseService {
  final controller = StreamController<WorkflowEvent>.broadcast();
  _FakeSse() : super(EngineProcessService());

  @override
  Stream<WorkflowEvent> get events => controller.stream;

  @override
  void dispose() => controller.close();
}

class _FakeApi extends ApiClient {
  final calls = <String>[];
  int? failWith;
  _FakeApi() : super(EngineProcessService());

  @override
  Future<void> resolvePermission(
    String sessionId,
    String requestId, {
    required bool allow,
  }) async {
    if (failWith != null) {
      throw DioException(
        requestOptions: RequestOptions(),
        response: Response(
            requestOptions: RequestOptions(), statusCode: failWith),
      );
    }
    calls.add('$sessionId/$requestId/${allow ? 'allow' : 'deny'}');
  }
}

WorkflowEvent _event(String type, {String request = 'r1'}) =>
    WorkflowEvent.fromJson({
      'eventType': type,
      'sessionId': 's1',
      'timestamp': 1,
      'data': {
        'requestId': request,
        'nodeId': 'n1',
        if (type == 'AGENT_PERMISSION_REQUEST') 'description': 'Run rm -rf',
      },
    });

void main() {
  late _FakeSse sse;
  late _FakeApi api;

  Widget app() => ProviderScope(
        overrides: [
          sseServiceProvider.overrideWithValue(sse),
          apiClientProvider.overrideWithValue(api),
        ],
        child: MaterialApp(
          theme: LoomTheme.light,
          home: const Scaffold(body: Center(child: PermissionPrompt())),
        ),
      );

  setUp(() {
    sse = _FakeSse();
    api = _FakeApi();
  });

  testWidgets('shows a request and sends Allow to the session route',
      (tester) async {
    await tester.pumpWidget(app());
    expect(find.byKey(const ValueKey('permission-prompt')), findsNothing);

    sse.controller.add(_event('AGENT_PERMISSION_REQUEST'));
    await tester.pump();
    expect(find.text('Run rm -rf'), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('permission-allow')));
    await tester.pump();

    expect(api.calls, ['s1/r1/allow']);
    expect(find.byKey(const ValueKey('permission-prompt')), findsNothing);
  });

  testWidgets('Deny sends the deny decision', (tester) async {
    await tester.pumpWidget(app());
    sse.controller.add(_event('AGENT_PERMISSION_REQUEST'));
    await tester.pump();

    await tester.tap(find.byKey(const ValueKey('permission-deny')));
    await tester.pump();

    expect(api.calls, ['s1/r1/deny']);
  });

  testWidgets('a resolved event removes the request', (tester) async {
    await tester.pumpWidget(app());
    sse.controller.add(_event('AGENT_PERMISSION_REQUEST'));
    await tester.pump();

    sse.controller.add(_event('AGENT_PERMISSION_RESOLVED'));
    await tester.pump();
    await tester.pump();

    expect(find.byKey(const ValueKey('permission-prompt')), findsNothing);
  });

  testWidgets('a sync drops requests resolved while disconnected and adds missed ones',
      (tester) async {
    await tester.pumpWidget(app());
    sse.controller.add(_event('AGENT_PERMISSION_REQUEST', request: 'stale'));
    await tester.pump();
    expect(find.text('Run rm -rf'), findsOneWidget);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_PERMISSIONS_SYNC',
      'timestamp': 1,
      'data': {
        'requests': [
          {
            'sessionId': 's1',
            'requestId': 'fresh',
            'nodeId': 'n1',
            'description': 'Edit main.dart',
          },
        ],
      },
    }));
    await tester.pump();
    await tester.pump();

    expect(find.text('Run rm -rf'), findsNothing);
    expect(find.text('Edit main.dart'), findsOneWidget);
  });

  testWidgets('keeps the request and shows an error when sending fails',
      (tester) async {
    api.failWith = 500;
    await tester.pumpWidget(app());
    sse.controller.add(_event('AGENT_PERMISSION_REQUEST'));
    await tester.pump();

    await tester.tap(find.byKey(const ValueKey('permission-allow')));
    await tester.pump();

    expect(find.byKey(const ValueKey('permission-prompt')), findsOneWidget);
    expect(find.textContaining('Could not send the decision'), findsOneWidget);
  });

  testWidgets('drops a request the engine no longer knows (404)',
      (tester) async {
    api.failWith = 404;
    await tester.pumpWidget(app());
    sse.controller.add(_event('AGENT_PERMISSION_REQUEST'));
    await tester.pump();

    await tester.tap(find.byKey(const ValueKey('permission-allow')));
    await tester.pump();

    expect(find.byKey(const ValueKey('permission-prompt')), findsNothing);
  });
}
