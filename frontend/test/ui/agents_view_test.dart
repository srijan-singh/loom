import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/agent_capabilities.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/ui/components/agent_card.dart';
import 'package:loom_ui/ui/components/confirm_dialog.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/screens/library/agent_detail_panel.dart';
import 'package:loom_ui/ui/screens/library/agents_tab_view.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

// ---------------------------------------------------------------------------
// Helpers & Fakes
// ---------------------------------------------------------------------------

class _FakeAgentsNotifier extends AgentsNotifier {
  _FakeAgentsNotifier(List<AgentDefinition> agents)
    : _agents = List.from(agents);

  final List<AgentDefinition> _agents;
  final List<AgentDefinition> createdCalls = [];
  final List<(String, AgentDefinition)> updatedCalls = [];
  final List<String> deletedCalls = [];
  Object? deleteError;

  @override
  Future<List<AgentDefinition>> build() async => List.from(_agents);

  @override
  Future<AgentDefinition> createAgent(AgentDefinition agent) async {
    createdCalls.add(agent);
    final created = agent.copyWith(id: 'new-agent-id');
    _agents.add(created);
    ref.invalidateSelf();
    return created;
  }

  @override
  Future<AgentDefinition> updateAgent(String id, AgentDefinition agent) async {
    updatedCalls.add((id, agent));
    final idx = _agents.indexWhere((a) => a.id == id);
    if (idx != -1) {
      _agents[idx] = agent;
    }
    ref.invalidateSelf();
    return agent;
  }

  @override
  Future<void> deleteAgent(String id) async {
    deletedCalls.add(id);
    if (deleteError != null) throw deleteError!;
    _agents.removeWhere((a) => a.id == id);
    ref.invalidateSelf();
  }
}

const _sampleAgent1 = AgentDefinition(
  id: 'ag-1',
  name: 'PR Review Bot',
  roleDescription: 'Automates PR reviews and checks lint.',
  createdAt: 100,
  updatedAt: 100,
);

const _sampleAgent2 = AgentDefinition(
  id: 'ag-2',
  name: 'Support Agent',
  roleDescription: 'Answers customer support queries.',
  createdAt: 200,
  updatedAt: 200,
);

const _caps = AgentCapabilities(
  source: CapabilitySource.http,
  mcpServers: [McpServerCapability(name: 'github', status: 'connected')],
  commands: [CommandCapability(name: 'review')],
);

Widget _buildTabView({
  required _FakeAgentsNotifier agentsNotifier,
  void Function(AgentDefinition)? onSelectAgent,
  VoidCallback? onNewAgent,
}) {
  return ProviderScope(
    overrides: [
      agentsProvider.overrideWith(() => agentsNotifier),
      agentCapabilitiesProvider.overrideWith((ref) async => _caps),
    ],
    child: MaterialApp(
      theme: LoomTheme.light,
      home: Scaffold(
        body: AgentsTabView(
          onSelectAgent: onSelectAgent,
          onNewAgent: onNewAgent,
        ),
      ),
    ),
  );
}

Widget _buildDetailPanel({
  AgentDefinition? agent,
  required _FakeAgentsNotifier agentsNotifier,
  VoidCallback? onClose,
  void Function(AgentDefinition)? onSaved,
  VoidCallback? onCancel,
}) {
  return ProviderScope(
    overrides: [
      agentsProvider.overrideWith(() => agentsNotifier),
      agentCapabilitiesProvider.overrideWith((ref) async => _caps),
    ],
    child: MaterialApp(
      theme: LoomTheme.light,
      home: Scaffold(
        body: AgentDetailPanel(
          agent: agent,
          onClose: onClose,
          onSaved: onSaved,
          onCancel: onCancel,
        ),
      ),
    ),
  );
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

void main() {
  group('AgentsTabView & AgentDetailPanel', () {
    // ── Requirement 1 ───────────────────────────────────────────────────────
    testWidgets('AgentsTabView renders list of agents', (tester) async {
      tester.view.physicalSize = const Size(1024, 768);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final notifier = _FakeAgentsNotifier([_sampleAgent1, _sampleAgent2]);

      await tester.pumpWidget(_buildTabView(agentsNotifier: notifier));
      await tester.pumpAndSettle();

      // Check agents are rendered
      expect(find.byType(AgentCard), findsNWidgets(2));
      expect(find.text('PR Review Bot'), findsOneWidget);
      expect(
        find.text('Automates PR reviews and checks lint.'),
        findsOneWidget,
      );
      expect(find.text('Support Agent'), findsOneWidget);
    });

    // ── Requirement 2 ───────────────────────────────────────────────────────
    testWidgets(
      'On wide screen (>= 800px), selecting an agent opens AgentDetailPanel in the right column',
      (tester) async {
        tester.view.physicalSize = const Size(1024, 768);
        tester.view.devicePixelRatio = 1.0;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);

        final notifier = _FakeAgentsNotifier([_sampleAgent1, _sampleAgent2]);

        await tester.pumpWidget(_buildTabView(agentsNotifier: notifier));
        await tester.pumpAndSettle();

        // Placeholder prompt when nothing is selected
        expect(
          find.text('Select an agent to view details or create a new one.'),
          findsOneWidget,
        );
        expect(find.byType(AgentDetailPanel), findsNothing);

        // Tap on the first agent card
        await tester.tap(find.text('PR Review Bot'));
        await tester.pumpAndSettle();

        // AgentDetailPanel should be displayed inline in right column
        expect(find.byType(AgentDetailPanel), findsOneWidget);
        expect(
          tester
              .widget<TextField>(find.byKey(const ValueKey('agent-name-field')))
              .controller!
              .text,
          'PR Review Bot',
        );
        expect(
          tester
              .widget<TextField>(find.byKey(const ValueKey('agent-role-field')))
              .controller!
              .text,
          'Automates PR reviews and checks lint.',
        );
      },
    );

    // ── Requirement 3 ───────────────────────────────────────────────────────
    testWidgets(
      'On narrow screen (< 800px), selecting an agent navigates to full screen editor',
      (tester) async {
        tester.view.physicalSize = const Size(500, 800);
        tester.view.devicePixelRatio = 1.0;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);

        final notifier = _FakeAgentsNotifier([_sampleAgent1, _sampleAgent2]);

        await tester.pumpWidget(_buildTabView(agentsNotifier: notifier));
        await tester.pumpAndSettle();

        // AgentDetailPanel is not in view initially
        expect(find.byType(AgentDetailPanel), findsNothing);

        // Tap an agent card
        await tester.tap(find.text('PR Review Bot'));
        await tester.pumpAndSettle();

        // Full screen route pushed with AgentDetailPanel
        expect(find.byType(AgentDetailPanel), findsOneWidget);
        expect(find.byKey(const ValueKey('agent-close-btn')), findsOneWidget);

        // Tapping close button pops the full-screen route
        await tester.tap(find.byKey(const ValueKey('agent-close-btn')));
        await tester.pumpAndSettle();

        expect(find.byType(AgentDetailPanel), findsNothing);
        expect(find.text('PR Review Bot'), findsOneWidget);
      },
    );

    // ── Requirement 6 ───────────────────────────────────────────────────────
    testWidgets('Submitting AgentDetailPanel saves agent and updates list', (
      tester,
    ) async {
      final notifier = _FakeAgentsNotifier([]);
      AgentDefinition? savedAgent;

      await tester.pumpWidget(
        _buildDetailPanel(
          agentsNotifier: notifier,
          onSaved: (agent) => savedAgent = agent,
        ),
      );
      await tester.pumpAndSettle();

      // Fill in name
      await tester.enterText(
        find.byKey(const ValueKey('agent-name-field')),
        'Newly Created Agent',
      );

      // Fill in role
      await tester.enterText(
        find.byKey(const ValueKey('agent-role-field')),
        'Autonomous task handler',
      );

      // Tap Save
      await tester.tap(find.byKey(const ValueKey('agent-save-btn')));
      await tester.pumpAndSettle();

      // Verify createAgent call
      expect(notifier.createdCalls.length, 1);
      final created = notifier.createdCalls.first;
      expect(created.name, 'Newly Created Agent');
      expect(created.roleDescription, 'Autonomous task handler');

      // Callback received
      expect(savedAgent, isNotNull);
      expect(savedAgent!.name, 'Newly Created Agent');
    });
    testWidgets('Guardrails and model are saved with the agent', (
      tester,
    ) async {
      final notifier = _FakeAgentsNotifier([]);

      await tester.pumpWidget(_buildDetailPanel(agentsNotifier: notifier));
      await tester.pumpAndSettle();

      await tester.enterText(
        find.byKey(const ValueKey('agent-name-field')),
        'Guarded',
      );
      await tester.enterText(
        find.byKey(const ValueKey('agent-guardrails-field')),
        'Never delete files',
      );
      await tester.enterText(
        find.byKey(const ValueKey('agent-model-field')),
        ' a/b ',
      );
      await tester.tap(find.byKey(const ValueKey('agent-save-btn')));
      await tester.pumpAndSettle();

      expect(notifier.createdCalls.single.guardrails, 'Never delete files');
      expect(notifier.createdCalls.single.model, 'a/b');
    });

    testWidgets('Suggested tools come from the agent and are saved', (
      tester,
    ) async {
      tester.view.physicalSize = const Size(800, 1600);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      final notifier = _FakeAgentsNotifier([]);

      await tester.pumpWidget(_buildDetailPanel(agentsNotifier: notifier));
      await tester.pumpAndSettle();

      await tester.enterText(
        find.byKey(const ValueKey('agent-name-field')),
        'Suggesting',
      );
      await tester.tap(find.byKey(const ValueKey('agent-suggest-github')));
      await tester.pump();
      await tester.tap(find.byKey(const ValueKey('agent-save-btn')));
      await tester.pumpAndSettle();

      expect(notifier.createdCalls.single.suggestedTools, ['github']);
    });

    testWidgets('Duplicate creates a copy of the agent', (tester) async {
      tester.view.physicalSize = const Size(1024, 768);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final notifier = _FakeAgentsNotifier([
        _sampleAgent1.copyWith(guardrails: 'g', model: 'm'),
      ]);
      await tester.pumpWidget(_buildTabView(agentsNotifier: notifier));
      await tester.pumpAndSettle();

      await tester.tap(find.byIcon(Icons.more_vert));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('agent-duplicate')));
      await tester.pumpAndSettle();

      final copy = notifier.createdCalls.single;
      expect(copy.name, 'Copy of PR Review Bot');
      expect(copy.roleDescription, _sampleAgent1.roleDescription);
      expect(copy.guardrails, 'g');
      expect(copy.model, 'm');
    });

    // ── Requirement 7 ───────────────────────────────────────────────────────
    testWidgets(
      'Deleting an agent shows ConfirmDialog and deletes item on confirmation',
      (tester) async {
        tester.view.physicalSize = const Size(1024, 768);
        tester.view.devicePixelRatio = 1.0;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);

        final notifier = _FakeAgentsNotifier([_sampleAgent1]);

        await tester.pumpWidget(_buildTabView(agentsNotifier: notifier));
        await tester.pumpAndSettle();

        expect(find.byType(AgentCard), findsOneWidget);

        // Open overflow menu on AgentCard
        await tester.tap(find.byIcon(Icons.more_vert));
        await tester.pumpAndSettle();

        // Tap Delete
        await tester.tap(find.byKey(const ValueKey('agent-delete')));
        await tester.pumpAndSettle();

        // Confirm dialog appears
        expect(find.byType(ConfirmDialog), findsOneWidget);
        expect(find.text('Delete agent?'), findsOneWidget);

        // Tap Confirm 'Delete'
        await tester.tap(find.text('Delete'));
        await tester.pumpAndSettle();

        // Verify deleteAgent called and item removed from list
        expect(notifier.deletedCalls, ['ag-1']);
        expect(find.byType(AgentCard), findsNothing);
        expect(find.byType(EmptyState), findsOneWidget);
      },
    );

    testWidgets('Delete failure shows SnackBar, keeps agent and selection', (
      tester,
    ) async {
      tester.view.physicalSize = const Size(1024, 768);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final notifier = _FakeAgentsNotifier([_sampleAgent1])
        ..deleteError = Exception('boom');

      await tester.pumpWidget(_buildTabView(agentsNotifier: notifier));
      await tester.pumpAndSettle();

      // Select the agent so the detail panel is open.
      await tester.tap(find.text('PR Review Bot'));
      await tester.pumpAndSettle();
      expect(find.byType(AgentDetailPanel), findsOneWidget);

      await tester.tap(find.byIcon(Icons.more_vert));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('agent-delete')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Delete'));
      await tester.pumpAndSettle();

      expect(notifier.deletedCalls, ['ag-1']);
      expect(find.byType(SnackBar), findsOneWidget);
      expect(find.textContaining('Delete failed'), findsOneWidget);
      expect(find.textContaining('boom'), findsOneWidget);
      expect(find.byType(AgentCard), findsOneWidget);
      expect(find.byType(AgentDetailPanel), findsOneWidget);
    });

    testWidgets(
      'Unsaved edits are preserved when agent object is replaced with same id',
      (tester) async {
        final notifier = _FakeAgentsNotifier([_sampleAgent1]);

        await tester.pumpWidget(
          _buildDetailPanel(agent: _sampleAgent1, agentsNotifier: notifier),
        );
        await tester.pumpAndSettle();

        await tester.enterText(
          find.byKey(const ValueKey('agent-name-field')),
          'Edited Name',
        );

        await tester.pumpWidget(
          _buildDetailPanel(
            agent: _sampleAgent1.copyWith(updatedAt: 999),
            agentsNotifier: notifier,
          ),
        );
        await tester.pumpAndSettle();

        expect(
          tester
              .widget<TextField>(find.byKey(const ValueKey('agent-name-field')))
              .controller!
              .text,
          'Edited Name',
        );
      },
    );

    testWidgets('Saving calls only onSaved when both callbacks are provided', (
      tester,
    ) async {
      final notifier = _FakeAgentsNotifier([_sampleAgent1]);
      var saved = 0;
      var closed = 0;

      await tester.pumpWidget(
        _buildDetailPanel(
          agent: _sampleAgent1,
          agentsNotifier: notifier,
          onSaved: (_) => saved++,
          onClose: () => closed++,
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.byKey(const ValueKey('agent-save-btn')));
      await tester.pumpAndSettle();

      expect(saved, 1);
      expect(closed, 0);
    });

    // ── Additional Edge Cases ───────────────────────────────────────────────
    testWidgets('Validation prevents save when name is empty', (tester) async {
      final notifier = _FakeAgentsNotifier([]);

      await tester.pumpWidget(_buildDetailPanel(agentsNotifier: notifier));
      await tester.pumpAndSettle();

      // Tap Save with empty name
      await tester.tap(find.byKey(const ValueKey('agent-save-btn')));
      await tester.pumpAndSettle();

      expect(find.text('Name is required'), findsOneWidget);
      expect(notifier.createdCalls, isEmpty);
    });

    testWidgets(
      'On wide screen, clicking + New button opens empty AgentDetailPanel in right column',
      (tester) async {
        tester.view.physicalSize = const Size(1024, 768);
        tester.view.devicePixelRatio = 1.0;
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);

        final notifier = _FakeAgentsNotifier([_sampleAgent1]);

        await tester.pumpWidget(_buildTabView(agentsNotifier: notifier));
        await tester.pumpAndSettle();

        // Click "+ New"
        await tester.tap(find.byKey(const ValueKey('new-agent-btn')));
        await tester.pumpAndSettle();

        expect(find.byType(AgentDetailPanel), findsOneWidget);
        expect(
          find.descendant(
            of: find.byType(AgentDetailPanel),
            matching: find.text('New Agent'),
          ),
          findsOneWidget,
        );
        expect(
          tester
              .widget<TextField>(find.byKey(const ValueKey('agent-name-field')))
              .controller!
              .text,
          '',
        );
      },
    );
  });
}
