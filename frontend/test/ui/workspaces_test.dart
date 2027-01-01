import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_markdown/flutter_markdown.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_riverpod/misc.dart' show Override;
import 'package:flutter_test/flutter_test.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/agent_execution.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/models/workflow_definition.dart'
    show WorkflowDefinition;
import 'package:loom_ui/models/workspace.dart';
import 'package:loom_ui/models/workspace_knowledge.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/engine_process_service.dart';
import 'package:loom_ui/ui/components/agent_execution_row.dart';
import 'package:loom_ui/ui/components/knowledge_card.dart';
import 'package:loom_ui/ui/components/workspace_card.dart';
import 'package:loom_ui/ui/screens/workspaces/knowledge_detail_screen.dart';
import 'package:loom_ui/ui/screens/workspaces/workspace_detail_screen.dart';
import 'package:loom_ui/ui/screens/workspaces/knowledge_tab.dart';
import 'package:loom_ui/ui/screens/workspaces/sessions_tab.dart';
import 'package:loom_ui/ui/screens/sessions_screen.dart';
import 'package:loom_ui/ui/screens/workspaces_screen.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';
import 'package:loom_ui/utils/format.dart';

const _ws = 'ws-1';
final _now = DateTime.now().millisecondsSinceEpoch;

class _FakeAgents extends AgentsNotifier {
  @override
  Future<List<AgentDefinition>> build() async => const [
    AgentDefinition(
      id: 'ag-1',
      name: 'Researcher',
      roleDescription: 'r',
      createdAt: 1,
      updatedAt: 1,
    ),
  ];
}

final _sessions = [
  Session(
    id: 's-run',
    workspaceId: _ws,
    workflowDefinitionId: 'wf',
    status: SessionStatus.running,
    startedAt: _now - 1000,
  ),
  Session(
    id: 's-done',
    workspaceId: _ws,
    workflowDefinitionId: 'wf',
    status: SessionStatus.completed,
    startedAt: _now - 3600 * 1000 * 3,
    completedAt: _now - 3600 * 1000 * 3 + 95000,
  ),
];

final _knowledge = [
  WorkspaceKnowledge(
    id: 'k-1',
    workspaceId: _ws,
    title: 'AI Trends',
    content: '# Heading\nLLMs everywhere',
    createdAt: _now,
    agentDefinitionId: 'ag-1',
    sessionId: 's-done',
  ),
  WorkspaceKnowledge(
    id: 'k-2',
    workspaceId: _ws,
    title: 'Database notes',
    content: 'Indexes matter',
    createdAt: _now,
  ),
];

List<Override> _overrides({
  List<Override> overrides = const [],
  List<Session>? sessions,
  List<WorkspaceKnowledge>? knowledge,
  bool throwKnowledge = false,
}) => [
  agentsProvider.overrideWith(_FakeAgents.new),
  workspaceSessionsProvider(_ws)
      .overrideWith((_) async => sessions ?? _sessions),
  sessionExecutionsProvider('s-done').overrideWith(
    (_) async => [
      AgentExecution(
        id: 'e-1',
        sessionId: 's-done',
        agentDefinitionId: 'ag-1',
        status: AgentExecutionStatus.completed,
        output: 'raw output text',
        report: '# Findings\nall good',
        startedAt: 1000,
        completedAt: 43000,
      ),
    ],
  ),
  workspaceKnowledgeProvider(_ws).overrideWith(
    (_) async => throwKnowledge
        ? throw Exception('Failed to load')
        : (knowledge ?? _knowledge),
  ),
  ...overrides,
];

Widget _app(
  Widget home, {
  List<Override> overrides = const [],
  List<Session>? sessions,
  List<WorkspaceKnowledge>? knowledge,
  bool throwKnowledge = false,
}) => ProviderScope(
  overrides: _overrides(
    overrides: overrides,
    sessions: sessions,
    knowledge: knowledge,
    throwKnowledge: throwKnowledge,
  ),
  child: MaterialApp(
    theme: LoomTheme.light,
    home: Scaffold(body: home),
  ),
);

/// Like [_app] but inside a router, for screens that navigate. `/workspaces`
/// shows [list] and `/workspaces/:id` shows [detail].
Widget _routedApp({
  required Widget list,
  required Widget Function(String id) detail,
  required _FakeApi api,
  String initial = '/workspaces',
  List<Session>? sessions,
  List<WorkspaceKnowledge>? knowledge,
}) => ProviderScope(
  overrides: _overrides(
    overrides: [
      apiClientProvider.overrideWithValue(api),
      workspacesProvider.overrideWith((_) async => []),
      workspaceProvider(_ws).overrideWith(
        (_) async => const Workspace(id: _ws, name: 'Research', createdAt: 1),
      ),
    ],
    sessions: sessions,
    knowledge: knowledge,
  ),
  child: MaterialApp.router(
    theme: LoomTheme.light,
    routerConfig: GoRouter(
      initialLocation: initial,
      routes: [
        GoRoute(
          path: '/workspaces',
          builder: (_, _) => Scaffold(body: list),
        ),
        GoRoute(
          path: '/workspaces/new',
          builder: (_, _) =>
              const Scaffold(body: WorkspacesScreen(openNewDialog: true)),
        ),
        GoRoute(
          path: '/workspaces/:id',
          builder: (_, state) => detail(state.pathParameters['id']!),
        ),
      ],
    ),
  ),
);

/// Records writes instead of calling the engine.
class _FakeApi extends ApiClient {
  final calls = <String>[];
  final bodies = <Object?>[];
  Object? deleteError;

  _FakeApi() : super(EngineProcessService());

  @override
  Future<dynamic> post(String path, {dynamic data}) async {
    calls.add('POST $path');
    bodies.add(data);
    return {'id': 'ws-new', 'name': data['name'], 'createdAt': 1};
  }

  @override
  Future<dynamic> put(String path, {dynamic data}) async {
    calls.add('PUT $path');
    bodies.add(data);
    return null;
  }

  @override
  Future<dynamic> delete(String path) async {
    calls.add('DELETE $path');
    if (deleteError != null) throw deleteError!;
    return null;
  }
}

/// Answers the first DELETE with [error], later ones with an empty result.
class _UnmergedApi extends _FakeApi {
  final DioException error;
  _UnmergedApi(this.error);

  @override
  Future<dynamic> delete(String path) async {
    calls.add('DELETE $path');
    if (calls.length == 1) throw error;
    return {'deletedSessions': 1};
  }
}

void main() {
  group('WorkspacesScreen', () {
    testWidgets('lists workspaces with activity and counts', (tester) async {
      await tester.pumpWidget(
        _app(
          const WorkspacesScreen(),
          overrides: [
            workspacesProvider.overrideWith(
              (_) async => [
                Workspace(
                  id: _ws,
                  name: 'Research',
                  createdAt: 1,
                  workflowCount: 1,
                  sessionCount: 3,
                  lastActiveAt: _now - 2 * 3600 * 1000,
                ),
              ],
            ),
          ],
        ),
      );
      await tester.pumpAndSettle();

      expect(find.byType(WorkspaceCard), findsOneWidget);
      expect(find.text('Research'), findsOneWidget);
      expect(find.text('Last active 2h ago'), findsOneWidget);
      expect(find.text('1 workflow · 3 sessions'), findsOneWidget);
      expect(find.text('+ New Workspace'), findsOneWidget);
    });

    testWidgets('shows the empty state', (tester) async {
      await tester.pumpWidget(
        _app(
          const WorkspacesScreen(),
          overrides: [workspacesProvider.overrideWith((_) async => [])],
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('No workspaces yet'), findsOneWidget);
      expect(find.text('Create one to get started.'), findsOneWidget);
    });
  });

  group('relativeTime', () {
    int ago(Duration d) => DateTime.now().subtract(d).millisecondsSinceEpoch;

    test('adds the year for dates in earlier years', () {
      final old = DateTime.now().subtract(const Duration(days: 800));
      expect(relativeTime(old.millisecondsSinceEpoch), contains('${old.year}'));
      expect(relativeTime(ago(const Duration(hours: 5))), '5h ago');
    });
  });

  group('NewWorkspaceDialog', () {
    Widget screen(_FakeApi api) => _routedApp(
      list: const WorkspacesScreen(),
      detail: (id) => Text('detail $id'),
      api: api,
    );

    testWidgets('creates the workspace and opens its detail', (tester) async {
      final api = _FakeApi();
      await tester.pumpWidget(screen(api));
      await tester.pumpAndSettle();

      await tester.tap(find.text('+ New Workspace'));
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField).first, 'Fresh');
      await tester.enterText(find.byType(TextField).last, 'About fresh');
      await tester.tap(find.text('Create'));
      await tester.pumpAndSettle();

      expect(api.calls, ['POST /workspaces']);
      expect(api.bodies.single, {
        'name': 'Fresh',
        'description': 'About fresh',
      });
      expect(find.text('detail ws-new'), findsOneWidget);
    });

    testWidgets('cancelling from /workspaces/new returns to the list', (
      tester,
    ) async {
      await tester.pumpWidget(
        _routedApp(
          initial: '/workspaces/new',
          list: const Text('list'),
          detail: (id) => Text('detail $id'),
          api: _FakeApi(),
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.text('Cancel'));
      await tester.pumpAndSettle();

      expect(find.text('list'), findsOneWidget);
    });

    testWidgets('requires a name', (tester) async {
      final api = _FakeApi();
      await tester.pumpWidget(screen(api));
      await tester.pumpAndSettle();

      await tester.tap(find.text('+ New Workspace'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Create'));
      await tester.pumpAndSettle();

      expect(find.text('Name is required'), findsOneWidget);
      expect(api.calls, isEmpty);
    });
  });

  group('WorkspaceDetailScreen', () {
    // No running session: its pulsing dot would keep pumpAndSettle from settling.
    final done = [_sessions[1]];

    Widget screen(_FakeApi api, {List<WorkspaceKnowledge>? knowledge}) =>
        _routedApp(
          initial: '/workspaces/$_ws',
          list: const Text('list'),
          detail: (id) => WorkspaceDetailScreen(workspaceId: id),
          api: api,
          sessions: done,
          knowledge: knowledge,
        );

    testWidgets('opens on the requested tab', (tester) async {
      await tester.pumpWidget(
        _routedApp(
          initial: '/workspaces/$_ws',
          list: const Text('list'),
          detail: (id) => WorkspaceDetailScreen(workspaceId: id, initialTab: 2),
          api: _FakeApi(),
          sessions: done,
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('Workspace knowledge store'), findsOneWidget);
    });

    Future<void> openMenu(WidgetTester tester, String item) async {
      await tester.tap(find.byIcon(Icons.more_vert_rounded));
      await tester.pumpAndSettle();
      await tester.tap(find.text(item));
      await tester.pumpAndSettle();
    }

    testWidgets('shows the name and the three tabs', (tester) async {
      await tester.pumpWidget(screen(_FakeApi()));
      await tester.pumpAndSettle();

      expect(find.text('Research'), findsOneWidget);
      expect(find.text('Sessions'), findsOneWidget);
      expect(find.text('Knowledge'), findsOneWidget);

      await tester.tap(find.text('Sessions'));
      await tester.pumpAndSettle();
      expect(find.text('Session #1'), findsOneWidget);

      await tester.tap(find.text('Knowledge'));
      await tester.pumpAndSettle();
      expect(find.text('Workspace knowledge store'), findsOneWidget);
    });

    testWidgets('renames through the overflow menu', (tester) async {
      final api = _FakeApi();
      await tester.pumpWidget(screen(api));
      await tester.pumpAndSettle();

      await openMenu(tester, 'Rename');
      await tester.enterText(find.byType(TextField), 'Renamed');
      await tester.pump();
      await tester.tap(find.text('Rename'));
      await tester.pumpAndSettle();

      expect(api.calls, ['PUT /workspaces/$_ws']);
      expect(api.bodies.single, {'name': 'Renamed'});
    });

    testWidgets('deletes after confirming and returns to the list', (
      tester,
    ) async {
      final api = _FakeApi();
      await tester.pumpWidget(screen(api));
      await tester.pumpAndSettle();

      await openMenu(tester, 'Delete');
      await tester.tap(find.text('Delete'));
      await tester.pumpAndSettle();

      expect(api.calls, ['DELETE /workspaces/$_ws']);
      expect(find.text('list'), findsOneWidget);
    });

    testWidgets('explains a 409 when a session is running', (tester) async {
      final api = _FakeApi()
        ..deleteError = DioException(
          requestOptions: RequestOptions(path: ''),
          response: Response(
            requestOptions: RequestOptions(path: ''),
            statusCode: 409,
          ),
          type: DioExceptionType.badResponse,
        );
      await tester.pumpWidget(screen(api));
      await tester.pumpAndSettle();

      await openMenu(tester, 'Delete');
      await tester.tap(find.text('Delete'));
      await tester.pumpAndSettle();

      expect(
        find.text('A session is still running in this workspace.'),
        findsOneWidget,
      );
      expect(find.text('Research'), findsOneWidget);
    });

    testWidgets('switching tabs preserves the knowledge scroll position', (
      tester,
    ) async {
      final many = [
        for (var i = 0; i < 30; i++)
          WorkspaceKnowledge(
            id: 'k$i',
            workspaceId: _ws,
            title: 'Report $i',
            content: 'content $i',
            createdAt: _now,
          ),
      ];
      await tester.pumpWidget(screen(_FakeApi(), knowledge: many));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Knowledge'));
      await tester.pumpAndSettle();

      final list = find.byKey(PageStorageKey('knowledge-$_ws'));
      final scrollable = find.descendant(
        of: list,
        matching: find.byType(Scrollable),
      );
      await tester.drag(list, const Offset(0, -400));
      await tester.pumpAndSettle();
      final before = tester.state<ScrollableState>(scrollable).position.pixels;
      expect(before, greaterThan(0));

      await tester.tap(find.text('Sessions'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Knowledge'));
      await tester.pumpAndSettle();

      expect(tester.state<ScrollableState>(scrollable).position.pixels, before);
    });
  });

  group('SessionsTab', () {
    Widget tab() => _app(SessionsTab(workspaceId: _ws, onOpenCanvas: () {}));

    testWidgets('numbers sessions oldest-first and hides [→] when running', (
      tester,
    ) async {
      await tester.pumpWidget(tab());
      await tester.pump();
      await tester.pump();

      expect(find.text('Session #2'), findsOneWidget); // running, newest
      expect(find.text('Session #1'), findsOneWidget);
      expect(find.byIcon(Icons.arrow_forward_rounded), findsOneWidget);
    });

    testWidgets('running row tap opens the canvas', (tester) async {
      var opened = 0;
      await tester.pumpWidget(
        _app(SessionsTab(workspaceId: _ws, onOpenCanvas: () => opened++)),
      );
      await tester.pump();
      await tester.pump();

      await tester.tap(find.text('Session #2'));
      expect(opened, 1);
      await tester.tap(find.text('Session #1'));
      expect(opened, 1);
    });

    testWidgets('[→] expands detail; output and report modals open', (
      tester,
    ) async {
      await tester.pumpWidget(tab());
      await tester.pump();
      await tester.pump();

      await tester.tap(find.byIcon(Icons.arrow_forward_rounded));
      await tester.pump();
      await tester.pump();

      expect(find.text('Started'), findsOneWidget);
      expect(find.text('Duration'), findsOneWidget);
      expect(find.text('1m 35s'), findsOneWidget);
      expect(find.text('Researcher'), findsOneWidget);
      expect(find.text('42s'), findsOneWidget);

      await tester.tap(find.text('View Full Output'));
      await tester.pump(const Duration(milliseconds: 400));
      expect(find.textContaining('raw output text'), findsOneWidget);
      await tester.tap(find.byIcon(Icons.close_rounded));
      await tester.pump(const Duration(milliseconds: 400));

      await tester.tap(find.text('View Reports'));
      await tester.pump(const Duration(milliseconds: 400));
      expect(find.byType(MarkdownBody), findsOneWidget);
      expect(find.text('Findings'), findsOneWidget);
    });

    testWidgets('shows the empty state', (tester) async {
      await tester.pumpWidget(
        _app(
          SessionsTab(workspaceId: _ws, onOpenCanvas: () {}),
          sessions: [],
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('No sessions yet'), findsOneWidget);
    });
  });

  group('KnowledgeTab', () {
    testWidgets('shows byline and filters by title/content client-side', (
      tester,
    ) async {
      await tester.pumpWidget(_app(const KnowledgeTab(workspaceId: _ws)));
      await tester.pump();
      await tester.pump();

      expect(find.byType(KnowledgeCard), findsNWidgets(2));
      expect(find.text('Researcher · Session #1'), findsOneWidget);

      await tester.enterText(find.byType(TextField), 'llms');
      await tester.pump();
      expect(find.byType(KnowledgeCard), findsOneWidget);
      expect(find.text('AI Trends'), findsOneWidget);

      await tester.enterText(find.byType(TextField), 'database');
      await tester.pump();
      expect(find.text('Database notes'), findsOneWidget);
      expect(find.text('AI Trends'), findsNothing);
    });

    testWidgets('offers to delete reports of removed sessions', (tester) async {
      final api = _FakeApi();
      await tester.pumpWidget(
        _app(
          const KnowledgeTab(workspaceId: _ws),
          overrides: [apiClientProvider.overrideWithValue(api)],
          knowledge: [
            ..._knowledge,
            WorkspaceKnowledge(
              id: 'k-3',
              workspaceId: _ws,
              title: 'Old finding',
              content: 'x',
              createdAt: _now,
              removedSession: 'Session #1',
            ),
          ],
        ),
      );
      await tester.pump();
      await tester.pump();

      expect(find.text('Session #1 (deleted)'), findsOneWidget);
      await tester.tap(find.text('Delete them'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Delete'));
      await tester.pumpAndSettle();

      expect(api.calls, ['DELETE /workspaces/$_ws/knowledge/k-3']);
    });

    testWidgets('shows the empty state', (tester) async {
      await tester.pumpWidget(
        _app(const KnowledgeTab(workspaceId: _ws), knowledge: []),
      );
      await tester.pumpAndSettle();
      expect(find.text('No reports yet'), findsOneWidget);
      expect(
        find.text('Run a workflow to generate knowledge.'),
        findsOneWidget,
      );
    });
  });

  testWidgets('KnowledgeDetailScreen renders markdown and metadata', (
    tester,
  ) async {
    await tester.pumpWidget(
      _app(const KnowledgeDetailScreen(workspaceId: _ws, knowledgeId: 'k-1')),
    );
    await tester.pump();
    await tester.pump();

    expect(find.byType(MarkdownBody), findsOneWidget);
    expect(find.text('Heading'), findsOneWidget);
    expect(find.textContaining('Researcher · Session #1'), findsOneWidget);
  });

  testWidgets(
    'KnowledgeDetailScreen shows Report not found for missing entry',
    (tester) async {
      await tester.pumpWidget(
        _app(
          const KnowledgeDetailScreen(
            workspaceId: _ws,
            knowledgeId: 'k-missing',
          ),
        ),
      );
      await tester.pump();
      await tester.pump();

      expect(find.text('Report not found'), findsOneWidget);
      expect(find.text('It may have been removed.'), findsOneWidget);
    },
  );

  testWidgets('KnowledgeDetailScreen shows load error with Retry on error', (
    tester,
  ) async {
    await tester.pumpWidget(
      _app(
        const KnowledgeDetailScreen(workspaceId: _ws, knowledgeId: 'k-1'),
        throwKnowledge: true,
      ),
    );
    await tester.pumpAndSettle();

    expect(find.text('Could not load knowledge'), findsOneWidget);
    expect(find.text('Retry'), findsOneWidget);
  });

  testWidgets('AgentExecutionRow shows dash when startedAt is zero', (
    tester,
  ) async {
    final execution = AgentExecution(
      id: 'e-queued',
      sessionId: 's-1',
      agentDefinitionId: 'ag-1',
      status: AgentExecutionStatus.completed,
      startedAt: 0,
      completedAt: 12345,
    );

    await tester.pumpWidget(
      _app(AgentExecutionRow(execution: execution, agentName: 'Researcher')),
    );
    await tester.pump();

    expect(find.text('Researcher'), findsOneWidget);
    expect(find.text('—'), findsOneWidget);
  });

  test('sessionTitles numbers each workspace separately; a name wins', () {
    Session s(String id, String ws, int at, {String? name}) => Session(
      id: id,
      workspaceId: ws,
      workflowDefinitionId: 'wf',
      status: SessionStatus.completed,
      startedAt: at,
      name: name,
    );
    final titles = sessionTitles([
      s('b2', 'b', 4),
      s('a2', 'a', 3, name: 'Baseline'),
      s('b1', 'b', 2),
      s('a1', 'a', 1),
    ]);
    expect(titles, {
      'a1': 'Session #1',
      'a2': 'Baseline',
      'b1': 'Session #1',
      'b2': 'Session #2',
    });
  });

  test('a session keeps its number when older sessions are gone', () {
    Session s(String id, int at, int? number) => Session(
      id: id,
      workspaceId: 'a',
      workflowDefinitionId: 'wf',
      status: SessionStatus.completed,
      startedAt: at,
      number: number,
    );
    final sessions = [s('x', 3, 3), s('y', 2, 2)]; // #1 was pruned
    expect(sessionTitles(sessions), {'x': 'Session #3', 'y': 'Session #2'});
    expect(nextSessionNumber(sessions), 4);
  });

  test('knowledgeByline uses the renamed session', () {
    final entry = WorkspaceKnowledge(
      id: 'k',
      workspaceId: _ws,
      title: 't',
      content: 'c',
      createdAt: 1,
      agentDefinitionId: 'ag-1',
      sessionId: 's-done',
    );
    expect(
      knowledgeByline(entry, {'ag-1': 'Researcher'}, {'s-done': 'Baseline'}),
      'Researcher · Baseline',
    );
  });

  test(
    'groupByWorkflow puts the workflow run last first, newest session first',
    () {
      Session s(String id, String? wf, int at) => Session(
        id: id,
        workspaceId: _ws,
        workflowDefinitionId: wf,
        status: SessionStatus.completed,
        startedAt: at,
      );
      final groups = groupByWorkflow([
        s('a1', 'a', 1),
        s('b2', 'b', 2),
        s('a3', 'a', 3),
        s('x4', null, 0),
      ]);
      expect(groups.map((g) => g.workflowId), ['a', 'b', null]);
      expect(groups.first.sessions.map((e) => e.id), ['a3', 'a1']);
    },
  );

  testWidgets(
    'WorkflowGroups lists sessions under their workflow and deletes it',
    (tester) async {
      final api = _FakeApi();
      // Short status words: the test font is wider than SessionRow's column.
      final sessions = [
        _sessions.first,
        Session(
          id: 's-failed',
          workspaceId: _ws,
          workflowDefinitionId: 'wf',
          status: SessionStatus.failed,
          startedAt: _now - 5000,
        ),
      ];
      await tester.pumpWidget(
        _app(
          WorkflowGroups(sessions: sessions),
          overrides: [
            apiClientProvider.overrideWithValue(api),
            allWorkflowsProvider.overrideWith(
              (_) async => const [
                WorkflowDefinition(id: 'wf', name: 'Pipeline'),
              ],
            ),
          ],
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('Pipeline · 2 sessions'), findsOneWidget);
      expect(find.text('Session #2'), findsOneWidget);

      await tester.tap(find.byTooltip('Delete workflow'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Delete'));
      await tester.pumpAndSettle();

      expect(api.calls, ['DELETE /workflows/wf']);
      expect(find.text('Deleted Pipeline.'), findsOneWidget);
    },
  );

  group('deleteDiscarding', () {
    final unmerged = DioException(
      requestOptions: RequestOptions(path: '/workflows/wf'),
      response: Response(
        requestOptions: RequestOptions(path: '/workflows/wf'),
        statusCode: 409,
        data: {
          'status': 'unmerged',
          'branches': ['loom/session-a'],
        },
      ),
    );

    test('retries with discardUnmerged once the user agrees', () async {
      final api = _UnmergedApi(unmerged);
      List<String>? asked;
      await deleteDiscarding(api, '/workflows/wf', (b) async {
        asked = b;
        return true;
      });
      expect(asked, ['loom/session-a']);
      expect(api.calls, [
        'DELETE /workflows/wf',
        'DELETE /workflows/wf?discardUnmerged=true',
      ]);
    });

    test('deletes nothing more when the user declines', () async {
      final api = _UnmergedApi(unmerged);
      await expectLater(
        deleteDiscarding(api, '/workflows/wf', (_) async => false),
        throwsA(isA<UnmergedWork>()),
      );
      expect(api.calls, ['DELETE /workflows/wf']);
    });
  });

  test('pruneSummary reports sessions kept for unmerged work', () {
    expect(
      pruneSummary({
        'deleted': 1,
        'keptKnowledge': 0,
        'keptSessions': 2,
        'leftover': ['x'],
      }),
      'Deleted 1 old session. 2 sessions were kept because of unmerged git '
      'work. Git could not remove 1 item (worktrees or branches); remove it '
      'by hand.',
    );
  });

  test('knowledgeByline marks a deleted session', () {
    final entry = WorkspaceKnowledge(
      id: 'k',
      workspaceId: _ws,
      title: 't',
      content: 'c',
      createdAt: 1,
      removedSession: 'Session #2',
    );
    expect(knowledgeByline(entry, {}, {}), 'Session #2 (deleted)');
  });
}
