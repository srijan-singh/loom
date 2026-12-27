import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/providers/canvas_providers.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/engine_process_service.dart';
import 'package:loom_ui/services/sse_service.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/canvas_toolbar.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/execution_status_bar.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/live_output_panel.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/node_widget.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/permission_request_banner.dart';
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
    expect(find.textContaining('git push origin main'), findsOneWidget);

    // Tap Allow
    await tester.tap(find.widgetWithText(LoomButton, 'Allow'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    expect(api.permissionCalls, contains('sess-123/req-999/allow'));
    expect(find.byType(PermissionRequestBanner), findsNothing);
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
