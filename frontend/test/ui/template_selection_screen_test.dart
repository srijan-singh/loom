import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/agent_capabilities.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/models/workflow_template.dart';
import 'package:loom_ui/providers/canvas_providers.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/engine_process_service.dart';
import 'package:loom_ui/services/sse_service.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/canvas_toolbar.dart';
import 'package:loom_ui/ui/screens/workspaces/template_selection_screen.dart';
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
  AgentCapabilities capabilities = const AgentCapabilities(
    agent: 'opencode',
    source: CapabilitySource.cli,
    mcpServers: [McpServerCapability(name: 'github', status: 'connected')],
  );
  List<WorkflowTemplate> templates = const [
    WorkflowTemplate(
      id: 'developer',
      name: 'Developer',
      description: 'Implement a change, then review it',
      icon: 'code',
      requiredCapabilities: [],
      workflowType: 'CHAIN',
    ),
    WorkflowTemplate(
      id: 'ux-designer',
      name: 'UX Designer',
      description: 'Research issues and design context',
      icon: 'palette',
      requiredCapabilities: ['GITHUB|JIRA', 'FIGMA|CANVA'],
      workflowType: 'SUPERVISOR',
    ),
  ];

  Completer<WorkflowDefinition>? applyCompleter;
  Object? applyError;
  int capabilityCalls = 0;
  String? appliedTemplateId;
  String? appliedWorkspaceId;
  List<String>? appliedCapabilities;

  _FakeApi() : super(EngineProcessService());

  @override
  Future<dynamic> get(String path,
      {Map<String, dynamic>? queryParameters}) async {
    return <dynamic>[];
  }

  @override
  Future<AgentCapabilities> getAgentCapabilities() async {
    capabilityCalls++;
    return capabilities;
  }

  @override
  Future<List<WorkflowTemplate>> getTemplates() async => templates;

  @override
  Future<WorkflowDefinition> applyTemplate(
    String templateId,
    String workspaceId, {
    List<String> capabilities = const [],
  }) async {
    appliedTemplateId = templateId;
    appliedWorkspaceId = workspaceId;
    appliedCapabilities = capabilities;
    if (applyError != null) throw applyError!;
    if (applyCompleter != null) return applyCompleter!.future;
    return WorkflowDefinition(
      id: 'wf-new-$templateId',
      name: templateId,
      type: 'CHAIN',
      nodes: const [
        WorkflowNode(id: 'start', label: 'Start', nodeType: NodeType.start),
        WorkflowNode(
          id: 'implementer',
          label: 'ImplementerAgent',
          nodeType: NodeType.worker,
          agentDefinitionId: 'ag-1',
        ),
      ],
      edges: const [],
      createdAt: 1,
      updatedAt: 1,
    );
  }
}

Widget _wrapRouter(
  _FakeApi api, {
  Duration pollInterval = const Duration(seconds: 10),
}) {
  final sse = _FakeSse();
  final router = GoRouter(
    initialLocation: '/workspaces/ws-1/templates',
    routes: [
      GoRoute(
        path: '/workspaces/:id',
        builder: (_, state) => Consumer(
          builder: (_, ref, _) {
            final id = state.pathParameters['id']!;
            ref.watch(canvasNotifierProvider(id));
            return Scaffold(body: Text('Canvas:$id'));
          },
        ),
      ),
      GoRoute(
        path: '/workspaces/:id/templates',
        builder: (_, state) => TemplateSelectionScreen(
          workspaceId: state.pathParameters['id']!,
          pollInterval: pollInterval,
        ),
      ),
    ],
  );

  return ProviderScope(
    overrides: [
      apiClientProvider.overrideWithValue(api),
      sseServiceProvider.overrideWithValue(sse),
    ],
    child: MaterialApp.router(
      theme: LoomTheme.light,
      routerConfig: router,
    ),
  );
}

void main() {
  testWidgets('CanvasToolbar disables Load Template when canChangeWorkflow is false',
      (tester) async {
    var tapped = false;
    await tester.pumpWidget(
      MaterialApp(
        theme: LoomTheme.light,
        home: Scaffold(
          body: CanvasToolbar(
            onRun: () {},
            onStop: () {},
            onNewWorkflow: () {},
            onLoadTemplate: () => tapped = true,
            canChangeWorkflow: false,
          ),
        ),
      ),
    );
    final btn = tester.widget<LoomButton>(
      find.widgetWithText(LoomButton, 'Load Template'),
    );
    expect(btn.onPressed, isNull);
    expect(tapped, isFalse);
  });

  testWidgets('TemplateSelectionScreen shows met, missing, and unknown chips and polls',
      (tester) async {
    final api = _FakeApi();
    await tester.pumpWidget(
      _wrapRouter(api, pollInterval: const Duration(milliseconds: 50)),
    );
    await tester.pumpAndSettle();

    expect(find.text('Developer'), findsOneWidget);
    expect(find.text('UX Designer'), findsOneWidget);
    expect(find.text('✓ GITHUB | JIRA'), findsOneWidget);
    expect(find.text('✗ FIGMA | CANVA · missing'), findsOneWidget);

    // Poll picks up updated capabilities (now unknown).
    api.capabilities = const AgentCapabilities(
      agent: 'claude',
      source: CapabilitySource.unknown,
    );
    await tester.pump(const Duration(milliseconds: 80));
    await tester.pumpAndSettle();

    expect(api.capabilityCalls, greaterThanOrEqualTo(2));
    expect(find.text('GITHUB | JIRA · unknown'), findsOneWidget);
    expect(find.text('FIGMA | CANVA · unknown'), findsOneWidget);
  });

  testWidgets('Missing capability warns, allows continue, sets workflow, and navigates back',
      (tester) async {
    final api = _FakeApi();
    final completer = Completer<WorkflowDefinition>();
    api.applyCompleter = completer;

    await tester.pumpWidget(_wrapRouter(api));
    await tester.pumpAndSettle();

    // Tap Use Template on UX Designer (second card, has missing FIGMA|CANVA).
    await tester.tap(find.widgetWithText(LoomButton, 'Use Template').at(1));
    await tester.pumpAndSettle();

    expect(find.textContaining('Some steps will be left out. Continue?'),
        findsOneWidget);
    expect(find.textContaining('This adds a new workflow to this workspace.'),
        findsOneWidget);

    await tester.tap(find.widgetWithText(LoomButton, 'Use Template').last);
    await tester.pump();

    // Spinner shown in button while in-flight.
    expect(find.byType(CircularProgressIndicator), findsOneWidget);

    completer.complete(
      WorkflowDefinition(
        id: 'wf-ux',
        name: 'UX Designer',
        type: 'SUPERVISOR',
        nodes: const [
          WorkflowNode(
            id: 'supervisor',
            label: 'Supervisor',
            nodeType: NodeType.supervisor,
          ),
        ],
        edges: const [],
        createdAt: 1,
        updatedAt: 1,
      ),
    );
    await tester.pumpAndSettle();

    // Navigated back to Canvas and activeWorkflow was set on CanvasNotifier.
    expect(api.appliedTemplateId, 'ux-designer');
    expect(api.appliedWorkspaceId, 'ws-1');
    expect(api.appliedCapabilities, ['GITHUB']);
    expect(find.text('Canvas:ws-1'), findsOneWidget);
    final container = ProviderScope.containerOf(
      tester.element(find.text('Canvas:ws-1')),
    );
    expect(container.read(canvasNotifierProvider('ws-1')).value.activeWorkflow?.id,
        'wf-ux');
  });

  testWidgets('Apply error shows SnackBar', (tester) async {
    final api = _FakeApi()..applyError = Exception('server error');
    await tester.pumpWidget(_wrapRouter(api));
    await tester.pumpAndSettle();

    // Developer template (no missing capabilities).
    await tester.tap(find.widgetWithText(LoomButton, 'Use Template').first);
    await tester.pumpAndSettle();
    expect(find.textContaining('Some steps will be left out'), findsNothing);

    await tester.tap(find.widgetWithText(LoomButton, 'Use Template').last);
    await tester.pumpAndSettle();

    expect(find.byType(SnackBar), findsOneWidget);
    expect(find.textContaining('Could not apply template'), findsOneWidget);
  });

  testWidgets('Only a failed GITHUB server triggers the omission warning',
      (tester) async {
    for (final githubStatus in ['failed', 'connected']) {
      final api = _FakeApi()
        ..capabilities = AgentCapabilities(
          agent: 'opencode',
          source: CapabilitySource.http,
          mcpServers: [
            McpServerCapability(name: 'github', status: githubStatus),
            const McpServerCapability(name: 'figma', status: 'connected'),
          ],
        );
      await tester.pumpWidget(_wrapRouter(api));
      await tester.pumpAndSettle();

      await tester.tap(find.widgetWithText(LoomButton, 'Use Template').at(1));
      await tester.pumpAndSettle();

      expect(find.textContaining('Some steps will be left out. Continue?'),
          githubStatus == 'failed' ? findsOneWidget : findsNothing);

      await tester.pumpWidget(const SizedBox());
    }
  });

  testWidgets('A rejected selection shows a message and does not navigate',
      (tester) async {
    final api = _FakeApi();
    await tester.pumpWidget(_wrapRouter(api));
    await tester.pumpAndSettle();

    final container = ProviderScope.containerOf(
      tester.element(find.text('Developer')),
    );
    final canvas = container.read(canvasNotifierProvider('ws-1'));
    canvas.value = canvas.value.copyWith(isStarting: true);

    await tester.tap(find.widgetWithText(LoomButton, 'Use Template').first);
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(LoomButton, 'Use Template').last);
    await tester.pumpAndSettle();

    expect(find.textContaining('Workflow saved but not selected'),
        findsOneWidget);
    expect(find.text('Canvas:ws-1'), findsNothing);
    expect(canvas.value.activeWorkflow, isNull);
  });
}
