import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/ui/components/agent_card.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/screens/library/agents_tab_view.dart';
import 'package:loom_ui/ui/screens/library_screen.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

// ---------------------------------------------------------------------------
// Test Data & Fakes
// ---------------------------------------------------------------------------

const _sampleAgent1 = AgentDefinition(
  id: 'ag-1',
  name: 'PR Review Bot',
  roleDescription: 'Automates PR reviews.',
  createdAt: 100,
  updatedAt: 100,
);

const _sampleAgent2 = AgentDefinition(
  id: 'ag-2',
  name: 'Support Agent',
  roleDescription: 'Answers user questions.',
  createdAt: 200,
  updatedAt: 200,
);

class _FakeAgentsNotifier extends AgentsNotifier {
  _FakeAgentsNotifier(List<AgentDefinition> agents)
    : _agents = List.from(agents);
  final List<AgentDefinition> _agents;

  @override
  Future<List<AgentDefinition>> build() async => List.from(_agents);

  @override
  Future<AgentDefinition> createAgent(AgentDefinition agent) async {
    final created = agent.copyWith(id: 'ag-new');
    _agents.add(created);
    ref.invalidateSelf();
    return created;
  }

  @override
  Future<AgentDefinition> updateAgent(String id, AgentDefinition agent) async {
    final idx = _agents.indexWhere((a) => a.id == id);
    if (idx != -1) _agents[idx] = agent;
    ref.invalidateSelf();
    return agent;
  }

  @override
  Future<void> deleteAgent(String id) async {
    _agents.removeWhere((a) => a.id == id);
    ref.invalidateSelf();
  }
}

class _ErrorAgentsNotifier extends AgentsNotifier {
  final String message;
  _ErrorAgentsNotifier(this.message);

  @override
  Future<List<AgentDefinition>> build() async => throw Exception(message);
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

Widget _buildLibraryScreen({
  List<AgentDefinition> agents = const [_sampleAgent1, _sampleAgent2],
}) {
  return ProviderScope(
    overrides: [agentsProvider.overrideWith(() => _FakeAgentsNotifier(agents))],
    child: MaterialApp(theme: LoomTheme.light, home: const LibraryScreen()),
  );
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

void main() {
  group('LibraryScreen', () {
    testWidgets('hosts the agents view directly without a TabBar', (
      tester,
    ) async {
      await tester.pumpWidget(_buildLibraryScreen());
      await tester.pumpAndSettle();

      expect(find.byType(TabBar), findsNothing);
      expect(find.byType(AgentsTabView), findsOneWidget);
    });

    testWidgets('renders live agent data', (tester) async {
      await tester.pumpWidget(_buildLibraryScreen());
      await tester.pumpAndSettle();

      expect(find.byType(AgentCard), findsNWidgets(2));
      expect(find.text('PR Review Bot'), findsOneWidget);
      expect(find.text('Support Agent'), findsOneWidget);
    });

    testWidgets('renders the agents empty state', (tester) async {
      await tester.pumpWidget(_buildLibraryScreen(agents: const []));
      await tester.pumpAndSettle();

      expect(find.byType(EmptyState), findsOneWidget);
      expect(find.text('No agents yet'), findsOneWidget);
    });

    testWidgets('renders the agents error state', (tester) async {
      final errorApp = ProviderScope(
        overrides: [
          agentsProvider.overrideWith(
            () => _ErrorAgentsNotifier('network_agent_fail'),
          ),
        ],
        child: MaterialApp(theme: LoomTheme.light, home: const LibraryScreen()),
      );

      await tester.pumpWidget(errorApp);
      await tester.pumpAndSettle();

      expect(find.textContaining('Failed to load agents'), findsOneWidget);
    });
  });
}
