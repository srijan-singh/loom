import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/supervisor_message.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/providers/canvas_providers.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/engine_process_service.dart';
import 'package:loom_ui/services/sse_service.dart';
import 'package:loom_ui/utils/workflow_editor.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/canvas_toolbar.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/execution_status_bar.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/live_output_panel.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/node_widget.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/permission_request_banner.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/supervisor_log.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas_tab.dart';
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
  final postCalls = <String, dynamic>{};
  final permissionCalls = <String>[];
  var sessionCreations = 0;
  var runCalls = 0;

  /// Run requests that fail, as when the response is lost.
  var failRuns = 0;

  _FakeApi() : super(EngineProcessService());

  @override
  Future<dynamic> get(String path,
      {Map<String, dynamic>? queryParameters}) async {
    // The recorded status of a run whose request was lost.
    return {
      'session': {'id': 'sess-123', 'status': 'CREATED'},
      'executions': [],
    };
  }

  @override
  Future<dynamic> post(String path, {dynamic data}) async {
    postCalls[path] = data;
    if (path == '/workflows') {
      final body = data as Map<String, dynamic>;
      return <String, dynamic>{
        'id': 'wf-created',
        'name': body['name'],
        'type': body['type'],
        'nodes': body['nodes'],
        'edges': body['edges'],
      };
    }
    if (path == '/sessions') {
      sessionCreations++;
      return {'id': 'sess-123'};
    }
    if (path.endsWith('/run')) {
      runCalls++;
      if (failRuns > 0) {
        failRuns--;
        throw Exception('response lost');
      }
      return {'status': 'started'};
    }
    if (path.endsWith('/stop')) {
      return {'status': 'stopping'};
    }
    return {};
  }

  final putCalls = <String, dynamic>{};
  final deleteCalls = <String>[];

  @override
  Future<dynamic> delete(String path) async {
    deleteCalls.add(path);
  }

  @override
  Future<dynamic> put(String path, {dynamic data}) async {
    putCalls[path] = data;
    return <String, dynamic>{
      'id': 'wf-1',
      'name': 'Research Pipeline',
      'type': 'CHAIN',
      ...(data as Map<String, dynamic>),
    };
  }

  @override
  Future<void> resolvePermission(
    String sessionId,
    String requestId, {
    required bool allow,
  }) async {
    permissionCalls.add('$sessionId/$requestId/${allow ? 'allow' : 'deny'}');
  }
}

class _FakeAgents extends AgentsNotifier {
  @override
  Future<List<AgentDefinition>> build() async => const [
        AgentDefinition(
          id: 'agent-researcher',
          name: 'Researcher Agent',
          roleDescription: 'Research specialist',
          createdAt: 100,
          updatedAt: 100,
        ),
      ];
}

final _testWorkflow = WorkflowDefinition(
  id: 'wf-1',
  name: 'Research Pipeline',
  type: 'CHAIN',
  nodes: const [
    WorkflowNode(
      id: 'start',
      label: 'Start Node',
      nodeType: NodeType.start,
      positionX: 0,
      positionY: 0,
    ),
    WorkflowNode(
      id: 'worker',
      label: 'Research Node',
      nodeType: NodeType.worker,
      agentDefinitionId: 'agent-researcher',
      positionX: 1,
      positionY: 0,
    ),
    WorkflowNode(
      id: 'end',
      label: 'End Node',
      nodeType: NodeType.end,
      positionX: 2,
      positionY: 0,
    ),
  ],
  edges: const [
    WorkflowEdge(
      id: 'e1',
      fromNodeId: 'start',
      toNodeId: 'worker',
      condition: EdgeCondition.always,
    ),
    WorkflowEdge(
      id: 'e2',
      fromNodeId: 'worker',
      toNodeId: 'end',
      condition: EdgeCondition.onSuccess,
    ),
  ],
);

Widget _buildCanvas({
  required _FakeSse sse,
  required _FakeApi api,
  String workspaceId = 'ws-test',
  List<WorkflowDefinition>? workflows,
}) {
  return ProviderScope(
    overrides: [
      sseServiceProvider.overrideWithValue(sse),
      apiClientProvider.overrideWithValue(api),
      agentsProvider.overrideWith(_FakeAgents.new),
      workspaceWorkflowsProvider(workspaceId)
          .overrideWith((_) async => workflows ?? [_testWorkflow]),
      workspaceSessionsProvider(workspaceId).overrideWith((_) async => []),
    ],
    child: MaterialApp(
      theme: ThemeData(
        extensions: const [LoomColors.light],
      ),
      home: Scaffold(
        body: CanvasTab(workspaceId: workspaceId),
      ),
    ),
  );
}

Future<void> _run(WidgetTester tester) async {
  await tester.tap(find.widgetWithText(LoomButton, 'Run'));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 50));
}

void main() {
  late _FakeSse sse;
  late _FakeApi api;

  setUp(() {
    sse = _FakeSse();
    api = _FakeApi();
  });

  tearDown(() {
    sse.dispose();
  });

  testWidgets('Idle canvas renders empty state when no workflow is loaded',
      (tester) async {
    await tester.pumpWidget(
      _buildCanvas(sse: sse, api: api, workflows: const []),
    );
    await tester.pumpAndSettle();

    expect(find.text('No workflow. Create one with New Workflow.'),
        findsOneWidget);
    expect(find.byType(CanvasToolbar), findsOneWidget);
  });

  testWidgets('Idle canvas renders workflow nodes with labels and agent names',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    expect(find.text('Research Pipeline'), findsOneWidget);
    expect(find.text('Start Node'), findsOneWidget);
    expect(find.text('Research Node'), findsOneWidget);
    expect(find.text('Researcher Agent'), findsOneWidget);
    expect(find.text('End Node'), findsOneWidget);
    expect(find.byType(InteractiveViewer), findsOneWidget);
    expect(find.byType(NodeWidget), findsNWidgets(3));
  });

  testWidgets('Run button starts session and transitions to live execution mode',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    final runBtn = find.widgetWithText(LoomButton, 'Run');
    expect(runBtn, findsOneWidget);

    await tester.tap(runBtn);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(api.postCalls.containsKey('/sessions'), isTrue);
    expect(api.postCalls.containsKey('/sessions/sess-123/run'), isTrue);
    expect(find.byType(ExecutionStatusBar), findsOneWidget);
    expect(find.text('Running Session #1'), findsOneWidget);
  });

  testWidgets('NODE_RUNNING event pulses node and selects it', (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    // Start session
    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'sess-123',
      'timestamp': 1000,
    }));
    await tester.pump();

    // Node running
    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'NODE_RUNNING',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1001,
    }));
    await tester.pump();

    expect(find.byType(LiveOutputPanel), findsOneWidget);
    expect(find.text('Research Node'), findsWidgets);
  });

  testWidgets('AGENT_TOKEN streams text into LiveOutputPanel', (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'sess-123',
      'timestamp': 1000,
    }));
    await tester.pump();

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_TOKEN',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1002,
      'data': {'token': 'Analyzing repository files...'},
    }));
    await tester.pump();

    expect(find.text('Analyzing repository files...'), findsOneWidget);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_TOKEN',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1003,
      'data': {'token': ' Found 12 components.'},
    }));
    await tester.pump();

    expect(find.text('Analyzing repository files... Found 12 components.'),
        findsOneWidget);
  });

  testWidgets('AGENT_TOOL_CALL and REPORT_WRITTEN append to output panel',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'sess-123',
      'timestamp': 1000,
    }));
    await tester.pump();

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_TOOL_CALL',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1004,
      'data': {'toolName': 'figma.get_comments'},
    }));
    await tester.pump();

    expect(find.textContaining('Calling figma.get_comments ▶'), findsOneWidget);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_REPORT_WRITTEN',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1005,
    }));
    await tester.pump();

    expect(find.textContaining('✓ Report saved'), findsOneWidget);
  });

  testWidgets('NODE_COMPLETED and NODE_FAILED update node visual indicators',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'sess-123',
      'timestamp': 1000,
    }));
    await tester.pump();

    // Complete start node
    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'NODE_COMPLETED',
      'sessionId': 'sess-123',
      'nodeId': 'start',
      'timestamp': 1002,
    }));
    await tester.pump();

    expect(find.byIcon(Icons.check_circle_rounded), findsOneWidget);

    // Fail worker node
    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'NODE_FAILED',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1003,
    }));
    await tester.pump();

    expect(find.byIcon(Icons.cancel_rounded), findsOneWidget);
  });

  testWidgets(
      'SESSION_COMPLETED dismisses execution bar and shows completion banner',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'sess-123',
      'timestamp': 1000,
    }));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byType(ExecutionStatusBar), findsOneWidget);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_COMPLETED',
      'sessionId': 'sess-123',
      'timestamp': 1010,
    }));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byType(ExecutionStatusBar), findsNothing);
    expect(find.text('Session #1 completed'), findsOneWidget);
  });

  testWidgets('AGENT_PERMISSION_REQUEST shows banner and allows/denies request',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'sess-123',
      'timestamp': 1000,
    }));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_PERMISSION_REQUEST',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1005,
      'data': {
        'requestId': 'req-999',
        'description': 'git push origin main',
      },
    }));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byType(PermissionRequestBanner), findsOneWidget);
    expect(
      find.descendant(
        of: find.byType(PermissionRequestBanner),
        matching: find.textContaining('git push origin main'),
      ),
      findsOneWidget,
    );

    // Tap Allow
    await tester.tap(find.widgetWithText(LoomButton, 'Allow'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(api.permissionCalls, contains('sess-123/req-999/allow'));
    expect(find.byType(PermissionRequestBanner), findsNothing);
  });

  testWidgets('A very long permission request keeps Allow and Deny reachable',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'sess-123',
      'timestamp': 1000,
    }));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_PERMISSION_REQUEST',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1005,
      'data': {
        'requestId': 'req-long',
        'description': List.generate(400, (i) => 'line $i of a long command')
            .join('\n'),
      },
    }));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    final banner = tester.getRect(find.byType(PermissionRequestBanner));
    final screen = tester.getRect(find.byType(CanvasTab));
    expect(banner.height, lessThan(screen.height / 2));
    final allow = tester.getRect(find.widgetWithText(LoomButton, 'Allow'));
    final deny = tester.getRect(find.widgetWithText(LoomButton, 'Deny'));
    expect(screen.contains(allow.center), isTrue);
    expect(screen.contains(deny.center), isTrue);

    await tester.tap(find.widgetWithText(LoomButton, 'Deny'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(api.permissionCalls, contains('sess-123/req-long/deny'));
  });

  testWidgets('An auto-approved request is logged in the output, no banner',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'sess-123',
      'timestamp': 1000,
    }));
    await tester.pump();
    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_TOKEN',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1004,
      'data': {'token': 'hi'},
    }));
    await tester.pump();
    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_PERMISSION_RESOLVED',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1005,
      'data': {
        'requestId': 'req-1',
        'decision': 'auto',
        'description': 'Run ls [commands]',
      },
    }));
    await tester.pump();

    expect(find.byType(PermissionRequestBanner), findsNothing);
    expect(find.textContaining('Auto-approved: Run ls [commands]'),
        findsOneWidget);
  });

  testWidgets('Stop button asks for confirmation and aborts session',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    // Start run
    await tester.tap(find.widgetWithText(LoomButton, 'Run'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byType(ExecutionStatusBar), findsOneWidget);

    // Tap Stop in ExecutionStatusBar
    await tester.tap(find.descendant(
      of: find.byType(ExecutionStatusBar),
      matching: find.widgetWithText(LoomButton, 'Stop'),
    ));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Stop this session?'), findsOneWidget);

    // Confirm Stop in dialog
    await tester.tap(find.descendant(
      of: find.byType(Dialog),
      matching: find.widgetWithText(LoomButton, 'Stop'),
    ));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(api.postCalls.containsKey('/sessions/sess-123/stop'), isTrue);
  });

  testWidgets('Idle canvas ignores session events it did not start',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_STARTED',
      'sessionId': 'other-session',
      'timestamp': 1000,
    }));
    await tester.pump();

    expect(find.byType(ExecutionStatusBar), findsNothing);
  });

  testWidgets('Running canvas ignores events of another session',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_FAILED',
      'sessionId': 'other-session',
      'timestamp': 1000,
    }));
    await tester.pump();

    expect(find.byType(ExecutionStatusBar), findsOneWidget);
  });

  testWidgets('Run is disabled while a worker node has no agent',
      (tester) async {
    final unassigned = WorkflowDefinition(
      id: 'wf-2',
      name: 'No Agent',
      type: 'CHAIN',
      nodes: const [
        WorkflowNode(
          id: 'worker',
          label: 'Worker',
          nodeType: NodeType.worker,
        ),
      ],
      edges: const [],
    );
    await tester.pumpWidget(
      _buildCanvas(sse: sse, api: api, workflows: [unassigned]),
    );
    await tester.pumpAndSettle();

    final run = tester.widget<LoomButton>(find.widgetWithText(LoomButton, 'Run'));
    expect(run.onPressed, isNull);
  });

  testWidgets('A lost run response keeps its session; Run resumes it',
      (tester) async {
    api.failRuns = 1;
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();
    await _run(tester);

    expect(find.byType(ExecutionStatusBar), findsNothing);
    expect(find.textContaining('Could not confirm'), findsOneWidget);

    await _run(tester);

    expect(api.sessionCreations, 1);
    expect(api.runCalls, 2);
    expect(find.byType(ExecutionStatusBar), findsOneWidget);
  });

  testWidgets('Switching workflows drops the previous run output',
      (tester) async {
    final other = WorkflowDefinition(
      id: 'wf-2',
      name: 'Second Pipeline',
      type: 'CHAIN',
      nodes: const [
        WorkflowNode(
          id: 'worker',
          label: 'Other Worker',
          nodeType: NodeType.worker,
          agentDefinitionId: 'agent-researcher',
        ),
      ],
      edges: const [],
    );
    await tester.pumpWidget(
      _buildCanvas(sse: sse, api: api, workflows: [_testWorkflow, other]),
    );
    await tester.pumpAndSettle();
    await _run(tester);

    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'AGENT_TOKEN',
      'sessionId': 'sess-123',
      'nodeId': 'worker',
      'timestamp': 1002,
      'data': {'token': 'output of the first run'},
    }));
    sse.controller.add(WorkflowEvent.fromJson({
      'eventType': 'SESSION_COMPLETED',
      'sessionId': 'sess-123',
      'timestamp': 1010,
    }));
    await tester.pump();
    expect(find.text('output of the first run'), findsOneWidget);

    await tester.tap(find.byType(DropdownButton<String>));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Second Pipeline').last);
    await tester.pumpAndSettle();

    expect(find.text('output of the first run'), findsNothing);
    expect(find.byType(LiveOutputPanel), findsNothing);
  });

  testWidgets('Add Agent saves a new worker and shows it', (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    await tester.tap(find.widgetWithText(LoomButton, 'Add Agent'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(LoomButton, 'Add'));
    await tester.pumpAndSettle();

    final sent = api.putCalls['/workflows/wf-1'] as Map<String, dynamic>;
    expect((sent['nodes'] as List).length, 4);
    expect(find.byType(NodeWidget), findsNWidgets(4));
  });

  testWidgets('Remove Agent needs a selected worker and drops it',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    LoomButton remove() => tester.widget<LoomButton>(
        find.widgetWithText(LoomButton, 'Remove Agent'));
    expect(remove().onPressed, isNull);

    await tester.tap(find.text('Research Node'));
    await tester.pumpAndSettle();
    expect(remove().onPressed, isNotNull);

    await tester.tap(find.widgetWithText(LoomButton, 'Remove Agent'));
    await tester.pumpAndSettle();
    await tester.tap(find.descendant(
      of: find.byType(Dialog),
      matching: find.widgetWithText(LoomButton, 'Remove'),
    ));
    await tester.pumpAndSettle();

    final sent = api.putCalls['/workflows/wf-1'] as Map<String, dynamic>;
    expect((sent['nodes'] as List).length, 2);
    expect(find.byType(NodeWidget), findsNWidgets(2));
  });

  testWidgets('Edit Agent renames the selected node and saves it',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    final edit = find.widgetWithText(LoomButton, 'Edit Agent');
    expect(tester.widget<LoomButton>(edit).onPressed, isNull);

    await tester.tap(find.text('Research Node'));
    await tester.pumpAndSettle();
    await tester.tap(edit);
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'Deep Research');
    await tester.pump();
    await tester.tap(find.widgetWithText(LoomButton, 'Save'));
    await tester.pumpAndSettle();

    final sent = api.putCalls['/workflows/wf-1'] as Map<String, dynamic>;
    final labels = [for (final n in sent['nodes'] as List) n['label']];
    expect(labels, contains('Deep Research'));
    expect(find.text('Deep Research'), findsOneWidget);
  });

  testWidgets('Rename workflow saves the new name', (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    await tester.tap(find.byType(PopupMenuButton<String>));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Rename workflow'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'Renamed WF');
    await tester.pump();
    await tester.tap(find.widgetWithText(LoomButton, 'Save'));
    await tester.pumpAndSettle();

    expect(api.putCalls['/workflows/wf-1'], {'name': 'Renamed WF'});
  });
  testWidgets('Auto-approve saves the chosen level in the workflow metadata',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    await tester.ensureVisible(find.text('Auto-approve: Ask every time'));
    await tester.tap(find.text('Auto-approve: Ask every time'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Reads + edits'));
    await tester.pumpAndSettle();

    final sent = api.putCalls['/workflows/wf-1'] as Map<String, dynamic>;
    expect((sent['metadata'] as Map)['autoApprove'], 'write');
  });



  testWidgets('Supervisor charter is saved in the workflow metadata',
      (tester) async {
    final supervisor = newSupervisorGraph('ag-1');
    await tester.pumpWidget(_buildCanvas(
      sse: sse,
      api: api,
      workflows: [
        WorkflowDefinition(
          id: 'wf-1',
          name: 'Supervised',
          type: 'SUPERVISOR',
          nodes: supervisor.nodes,
          edges: supervisor.edges,
        ),
      ],
    ));
    await tester.pumpAndSettle();

    await tester.ensureVisible(find.text('Supervisor rules'));
    await tester.tap(find.widgetWithText(LoomButton, 'Supervisor rules'));
    await tester.pumpAndSettle();
    await tester.enterText(
        find.widgetWithText(TextField, 'What it supervises'), 'The API');
    await tester.tap(find.text('I review each decision'));
    await tester.tap(find.widgetWithText(LoomButton, 'Save'));
    await tester.pumpAndSettle();

    final sent = api.putCalls['/workflows/wf-1'] as Map<String, dynamic>;
    final charter = (sent['metadata'] as Map)['supervisor'] as Map;
    expect(charter['scope'], 'The API');
    expect(charter['reviewDecisions'], true);
    expect(charter['verifyWorkers'], false);
  });

  testWidgets('A held decision can be approved and a note sent',
      (tester) async {
    await tester.pumpWidget(ProviderScope(
      overrides: [
        apiClientProvider.overrideWithValue(api),
        supervisorMessagesProvider('sess-1').overrideWith((_) async => [
              const SupervisorMessage(
                id: 'm1',
                sender: 'supervisor',
                recipient: 'user',
                kind: 'review',
                text: 'Dispatch to [agent-1]',
                createdAt: 1,
              ),
              // A note sent while the decision is held does not answer it.
              const SupervisorMessage(
                id: 'm2',
                sender: 'user',
                recipient: 'supervisor',
                kind: 'note',
                text: 'wait',
                createdAt: 2,
              ),
            ]),
      ],
      child: MaterialApp(
        theme: ThemeData(extensions: const [LoomColors.light]),
        home: const Scaffold(
          body: SupervisorLogPanel(
            running: true,
            sessionId: 'sess-1',
            workers: {'agent-1': 'Coder'},
            names: {'supervisor': 'Lead', 'agent-1': 'Coder'},
          ),
        ),
      ),
    ));
    await tester.pumpAndSettle();

    expect(find.textContaining('Lead → You (review)'), findsOneWidget);
    await tester.tap(find.widgetWithText(LoomButton, 'Approve'));
    await tester.enterText(find.byType(TextField), 'use tests');
    await tester.testTextInput.receiveAction(TextInputAction.done);
    await tester.pumpAndSettle();

    expect(api.postCalls['/sessions/sess-1/decision/approve'],
        {'reviewId': 'm1'});
    expect(api.postCalls['/sessions/sess-1/messages'], {'text': 'use tests'});
  });

  testWidgets('Delete workflow asks first, then removes it', (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    await tester.tap(find.byType(PopupMenuButton<String>));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Delete workflow'));
    await tester.pumpAndSettle();
    expect(api.deleteCalls, isEmpty);

    await tester.tap(find.descendant(
      of: find.byType(Dialog),
      matching: find.widgetWithText(LoomButton, 'Delete'),
    ));
    await tester.pumpAndSettle();

    expect(api.deleteCalls, ['/workflows/wf-1']);
    expect(find.text('No workflow. Create one with New Workflow.'),
        findsOneWidget);
  });

  testWidgets('Undo restores the graph before the last edit', (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    LoomButton undo() =>
        tester.widget<LoomButton>(find.widgetWithText(LoomButton, 'Undo'));
    expect(undo().onPressed, isNull);

    await tester.tap(find.widgetWithText(LoomButton, 'Add Agent'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(LoomButton, 'Add'));
    await tester.pumpAndSettle();
    expect(find.byType(NodeWidget), findsNWidgets(4));
    expect(undo().onPressed, isNotNull);

    await tester.tap(find.widgetWithText(LoomButton, 'Undo'));
    await tester.pumpAndSettle();

    final sent = api.putCalls['/workflows/wf-1'] as Map<String, dynamic>;
    expect((sent['nodes'] as List).length, 3);
    expect(find.byType(NodeWidget), findsNWidgets(3));
    expect(undo().onPressed, isNull);
  });

  testWidgets('Add Agent as a branch of the selected node', (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    await tester.tap(find.text('Research Node'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(LoomButton, 'Add Agent'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Branch'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(LoomButton, 'Add'));
    await tester.pumpAndSettle();

    final sent = api.putCalls['/workflows/wf-1'] as Map<String, dynamic>;
    expect((sent['nodes'] as List).length, 4);
    // start->worker, worker->end and the branch's two edges.
    expect((sent['edges'] as List).length, 4);
  });

  testWidgets('Removing the last agent of a supervisor is refused',
      (tester) async {
    final supervisor = WorkflowDefinition(
      id: 'wf-s',
      name: 'Sup',
      type: 'SUPERVISOR',
      nodes: const [
        WorkflowNode(
          id: 'supervisor',
          label: 'Boss',
          nodeType: NodeType.supervisor,
          agentDefinitionId: 'agent-researcher',
        ),
        WorkflowNode(
          id: 'agent-1',
          label: 'Only Worker',
          nodeType: NodeType.worker,
          agentDefinitionId: 'agent-researcher',
          positionY: 1,
        ),
      ],
      edges: const [
        WorkflowEdge(
          id: 'e',
          fromNodeId: 'supervisor',
          toNodeId: 'agent-1',
          condition: EdgeCondition.always,
        ),
      ],
    );
    await tester.pumpWidget(
      _buildCanvas(sse: sse, api: api, workflows: [supervisor]),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('Only Worker'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(LoomButton, 'Remove Agent'));
    await tester.pumpAndSettle();
    await tester.tap(find.descendant(
      of: find.byType(Dialog),
      matching: find.widgetWithText(LoomButton, 'Remove'),
    ));
    await tester.pumpAndSettle();

    expect(api.putCalls, isEmpty);
    expect(find.textContaining('at least one agent'), findsOneWidget);
  });

  testWidgets('Duplicate workflow creates and links a copy', (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    await tester.tap(find.byType(PopupMenuButton<String>));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Duplicate workflow'));
    await tester.pumpAndSettle();

    final sent = api.postCalls['/workflows'] as Map<String, dynamic>;
    expect(sent['name'], 'Research Pipeline (copy)');
    expect(sent['type'], 'CHAIN');
    expect((sent['nodes'] as List).length, 3);
    expect((sent['edges'] as List).length, 2);
    expect(
      api.postCalls.containsKey('/workspaces/ws-test/workflows/wf-created'),
      isTrue,
    );
    expect(find.text('Research Pipeline (copy)'), findsOneWidget);
  });

  testWidgets('New Workflow asks for the type and creates a supervisor',
      (tester) async {
    await tester.pumpWidget(_buildCanvas(sse: sse, api: api));
    await tester.pumpAndSettle();

    await tester.tap(find.widgetWithText(LoomButton, 'New Workflow'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Supervisor'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Researcher Agent').last);
    await tester.pumpAndSettle();

    final sent = api.postCalls['/workflows'] as Map<String, dynamic>;
    expect(sent['type'], 'SUPERVISOR');
    expect((sent['nodes'] as List).length, 2);
    expect(
      api.postCalls.containsKey('/workspaces/ws-test/workflows/wf-created'),
      isTrue,
    );
    expect(find.text('New Supervisor Workflow'), findsOneWidget);
    expect(find.text('Supervisor'), findsOneWidget);
  });

  testWidgets('Toolbar selector switches between linked workflows',
      (tester) async {
    final other = WorkflowDefinition(
      id: 'wf-2',
      name: 'Second Pipeline',
      type: 'CHAIN',
      nodes: const [
        WorkflowNode(id: 'solo', label: 'Solo Node', nodeType: NodeType.start),
      ],
      edges: const [],
    );
    await tester.pumpWidget(
      _buildCanvas(sse: sse, api: api, workflows: [_testWorkflow, other]),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byType(DropdownButton<String>));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Second Pipeline').last);
    await tester.pumpAndSettle();

    expect(find.text('Solo Node'), findsOneWidget);
    expect(find.text('Research Node'), findsNothing);
  });
}
