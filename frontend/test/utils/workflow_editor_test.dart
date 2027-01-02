import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/utils/workflow_editor.dart';

WorkflowDefinition _chain() {
  final g = newChainGraph('a1');
  return WorkflowDefinition(
    id: 'wf',
    name: 'c',
    type: 'CHAIN',
    nodes: g.nodes,
    edges: g.edges,
  );
}

WorkflowDefinition _supervisor() {
  final g = newSupervisorGraph('a1');
  return WorkflowDefinition(
    id: 'wf',
    name: 's',
    type: 'SUPERVISOR',
    nodes: g.nodes,
    edges: g.edges,
  );
}

Set<String> _links(WorkflowGraph g) => {
  for (final e in g.edges) '${e.fromNodeId}>${e.toNodeId}',
};

void main() {
  test('chain: addAgent inserts the worker before End', () {
    final g = addAgent(_chain(), 'a2');

    expect(_links(g), {'start>agent-1', 'agent-1>agent-2', 'agent-2>end'});
    final end = g.nodes.firstWhere((n) => n.id == 'end');
    final added = g.nodes.firstWhere((n) => n.id == 'agent-2');
    expect(added.agentDefinitionId, 'a2');
    expect(added.positionX, 2);
    expect(end.positionX, 3);
  });

  test('chain: removeAgent joins its neighbours and closes the gap', () {
    final two = _chain();
    final added = addAgent(two, 'a2');
    final wf = two.copyWith(nodes: added.nodes, edges: added.edges);

    final g = removeAgent(wf, 'agent-1');

    expect(_links(g), {'start>agent-2', 'agent-2>end'});
    expect(g.nodes.map((n) => n.id), ['start', 'end', 'agent-2']);
    expect(g.nodes.firstWhere((n) => n.id == 'agent-2').positionX, 1);
    expect(g.nodes.firstWhere((n) => n.id == 'end').positionX, 2);
    expect(
      g.edges.firstWhere((e) => e.toNodeId == 'agent-2').condition,
      EdgeCondition.always,
    );
  });

  test('supervisor: addAgent adds a worker fed by the supervisor', () {
    final g = addAgent(_supervisor(), 'a2');

    expect(_links(g), {'supervisor>agent-1', 'supervisor>agent-2'});
    final added = g.nodes.firstWhere((n) => n.id == 'agent-2');
    expect(added.nodeType, NodeType.worker);
    expect(added.positionY, 1);
    expect(added.positionX, 1);
  });

  test('supervisor: removeAgent drops the worker and its edge', () {
    final g = removeAgent(_supervisor(), 'agent-1');

    expect(g.nodes.map((n) => n.id), ['supervisor']);
    expect(g.edges, isEmpty);
  });

  test('addAgent reuses a freed id', () {
    final wf = _chain();
    final g = addAgent(wf, 'a2');
    final wf2 = wf.copyWith(nodes: g.nodes, edges: g.edges);
    final removed = removeAgent(wf2, 'agent-1');
    final wf3 = wf2.copyWith(nodes: removed.nodes, edges: removed.edges);

    final again = addAgent(wf3, 'a3');

    expect(again.nodes.map((n) => n.id).toSet().length, again.nodes.length);
  });

  test('chain: addAgent after a node inserts it in the middle', () {
    final one = _chain();
    final two = addAgent(one, 'a2');
    final wf = one.copyWith(nodes: two.nodes, edges: two.edges);

    final g = addAgent(wf, 'a3', afterNodeId: 'start');

    expect(_links(g), {
      'start>agent-3',
      'agent-3>agent-1',
      'agent-1>agent-2',
      'agent-2>end',
    });
    double x(String id) => g.nodes.firstWhere((n) => n.id == id).positionX;
    expect(
      [x('start'), x('agent-3'), x('agent-1'), x('agent-2'), x('end')],
      [0, 1, 2, 3, 4],
    );
  });

  test('editAgent renames a node and swaps its agent', () {
    final g = editAgent(_chain(), 'agent-1', label: 'Reviewer', agentId: 'a9');

    final n = g.nodes.firstWhere((n) => n.id == 'agent-1');
    expect(n.label, 'Reviewer');
    expect(n.agentDefinitionId, 'a9');
    expect(g.nodes.length, 3);
    expect(g.edges.length, 2);
  });

  WorkflowDefinition withGraph(WorkflowDefinition wf, WorkflowGraph g) =>
      wf.copyWith(nodes: g.nodes, edges: g.edges);

  test('chain: a branch shares the predecessors and successors', () {
    final g = addAgent(
      _chain(),
      'a2',
      afterNodeId: 'agent-1',
      placement: AgentPlacement.branch,
    );

    expect(_links(g), {
      'start>agent-1',
      'start>agent-2',
      'agent-1>end',
      'agent-2>end',
    });
    final branch = g.nodes.firstWhere((n) => n.id == 'agent-2');
    expect([branch.positionX, branch.positionY], [1, 1]);
  });

  test('chain: removing one branch does not add a bypass edge', () {
    final wf = withGraph(
      _chain(),
      addAgent(
        _chain(),
        'a2',
        afterNodeId: 'agent-1',
        placement: AgentPlacement.branch,
      ),
    );

    final g = removeAgent(wf, 'agent-2');

    expect(_links(g), {'start>agent-1', 'agent-1>end'});
  });

  test('branching is only offered from a chain worker', () {
    expect(canBranchFrom(_chain(), 'agent-1'), isTrue);
    expect(canBranchFrom(_chain(), 'start'), isFalse);
    expect(canBranchFrom(_supervisor(), 'agent-1'), isFalse);
  });

  test('editAgent sets when a node runs, and runCondition reads it', () {
    final two = withGraph(_chain(), addAgent(_chain(), 'a2'));
    expect(runCondition(two, 'agent-1'), isNull); // follows Start
    expect(runCondition(two, 'agent-2'), EdgeCondition.onSuccess);

    final g = editAgent(
      two,
      'agent-2',
      label: 'Fallback',
      agentId: 'a2',
      runWhen: EdgeCondition.onFailure,
    );

    expect(
      g.edges.firstWhere((e) => e.toNodeId == 'agent-2').condition,
      EdgeCondition.onFailure,
    );
    expect(
      runCondition(two.copyWith(nodes: g.nodes, edges: g.edges), 'agent-2'),
      EdgeCondition.onFailure,
    );
  });

  test('editAgent sets the input format of an agent that follows another', () {
    final two = withGraph(_chain(), addAgent(_chain(), 'a2'));
    expect(canSetContract(two, 'agent-1'), isFalse); // follows Start
    expect(canSetContract(two, 'agent-2'), isTrue);
    expect(canSetContract(_supervisor(), 'agent-1'), isFalse);

    final g = editAgent(
      two,
      'agent-2',
      label: 'B',
      agentId: 'a2',
      contract: ' JSON with key x ',
      verifyContract: true,
    );
    final wf = two.copyWith(nodes: g.nodes, edges: g.edges);
    const format = (contract: 'JSON with key x', verify: true);

    expect(inputContract(wf, 'agent-2'), format);
    // Editing the name alone leaves the contract as it is.
    final renamed = editAgent(wf, 'agent-2', label: 'C', agentId: 'a2');
    expect(
      inputContract(
        wf.copyWith(nodes: renamed.nodes, edges: renamed.edges),
        'agent-2',
      ),
      format,
    );
    // A blank format clears it and the check with it.
    final cleared = editAgent(
      wf,
      'agent-2',
      label: 'B',
      agentId: 'a2',
      contract: ' ',
      verifyContract: true,
    );
    expect(
      inputContract(
        wf.copyWith(nodes: cleared.nodes, edges: cleared.edges),
        'agent-2',
      ),
      (contract: '', verify: false),
    );
  });

  test('graphProblem rejects a chain that cannot reach End on success', () {
    final two = withGraph(_chain(), addAgent(_chain(), 'a2'));
    final failureOnly = editAgent(
      two,
      'agent-2',
      label: 'x',
      agentId: 'a2',
      runWhen: EdgeCondition.onFailure,
    );

    expect(graphProblem(two, failureOnly), isNotNull);
    expect(graphProblem(two, addAgent(two, 'a3')), isNull);
  });

  test('graphProblem rejects a supervisor without workers', () {
    final wf = _supervisor();

    expect(graphProblem(wf, removeAgent(wf, 'agent-1')), isNotNull);
    expect(graphProblem(wf, addAgent(wf, 'a2')), isNull);
  });

  test('addAgent after node keeps onFailure edges and preserves always', () {
    final wf = WorkflowDefinition(
      id: 'wf',
      name: 'c',
      type: 'CHAIN',
      nodes: const [
        WorkflowNode(id: 'start', label: 'Start', nodeType: NodeType.start),
        WorkflowNode(
          id: 'agent-1',
          label: 'A1',
          nodeType: NodeType.worker,
          agentDefinitionId: 'a1',
          positionX: 1,
        ),
        WorkflowNode(
          id: 'fallback',
          label: 'Fallback',
          nodeType: NodeType.worker,
          agentDefinitionId: 'a2',
          positionX: 1,
          positionY: 1,
        ),
        WorkflowNode(
          id: 'end',
          label: 'End',
          nodeType: NodeType.end,
          positionX: 2,
        ),
      ],
      edges: const [
        WorkflowEdge(
          id: 'start->agent-1',
          fromNodeId: 'start',
          toNodeId: 'agent-1',
          condition: EdgeCondition.always,
        ),
        WorkflowEdge(
          id: 'agent-1->end',
          fromNodeId: 'agent-1',
          toNodeId: 'end',
          condition: EdgeCondition.onSuccess,
        ),
        WorkflowEdge(
          id: 'agent-1->fallback',
          fromNodeId: 'agent-1',
          toNodeId: 'fallback',
          condition: EdgeCondition.onFailure,
        ),
        WorkflowEdge(
          id: 'fallback->end',
          fromNodeId: 'fallback',
          toNodeId: 'end',
          condition: EdgeCondition.onSuccess,
        ),
      ],
    );

    final afterStart = addAgent(wf, 'a3', afterNodeId: 'start');
    expect(
      afterStart.edges
          .firstWhere((e) => e.fromNodeId == 'agent-2' && e.toNodeId == 'agent-1')
          .condition,
      EdgeCondition.always,
    );

    final afterWorker = addAgent(wf, 'a3', afterNodeId: 'agent-1');
    expect(
      afterWorker.edges.any(
        (e) =>
            e.fromNodeId == 'agent-1' &&
            e.toNodeId == 'fallback' &&
            e.condition == EdgeCondition.onFailure,
      ),
      isTrue,
    );
    expect(
      afterWorker.edges.any(
        (e) => e.fromNodeId == 'agent-2' && e.toNodeId == 'end',
      ),
      isTrue,
    );
  });

  test('removeAgent preserves success route when only failure route remains', () {
    final wf = WorkflowDefinition(
      id: 'wf',
      name: 'c',
      type: 'CHAIN',
      nodes: const [
        WorkflowNode(id: 'start', label: 'Start', nodeType: NodeType.start),
        WorkflowNode(
          id: 'agent-1',
          label: 'A1',
          nodeType: NodeType.worker,
          agentDefinitionId: 'a1',
          positionX: 1,
        ),
        WorkflowNode(
          id: 'agent-2',
          label: 'A2',
          nodeType: NodeType.worker,
          agentDefinitionId: 'a2',
          positionX: 2,
        ),
        WorkflowNode(
          id: 'fallback',
          label: 'Fallback',
          nodeType: NodeType.worker,
          agentDefinitionId: 'a3',
          positionX: 2,
          positionY: 1,
        ),
        WorkflowNode(
          id: 'end',
          label: 'End',
          nodeType: NodeType.end,
          positionX: 3,
        ),
      ],
      edges: const [
        WorkflowEdge(
          id: 'start->agent-1',
          fromNodeId: 'start',
          toNodeId: 'agent-1',
          condition: EdgeCondition.always,
        ),
        WorkflowEdge(
          id: 'agent-1->agent-2',
          fromNodeId: 'agent-1',
          toNodeId: 'agent-2',
          condition: EdgeCondition.onSuccess,
        ),
        WorkflowEdge(
          id: 'agent-1->fallback',
          fromNodeId: 'agent-1',
          toNodeId: 'fallback',
          condition: EdgeCondition.onFailure,
        ),
        WorkflowEdge(
          id: 'agent-2->end',
          fromNodeId: 'agent-2',
          toNodeId: 'end',
          condition: EdgeCondition.onSuccess,
        ),
        WorkflowEdge(
          id: 'fallback->end',
          fromNodeId: 'fallback',
          toNodeId: 'end',
          condition: EdgeCondition.onSuccess,
        ),
      ],
    );

    final g = removeAgent(wf, 'agent-2');
    expect(
      g.edges.any(
        (e) =>
            e.fromNodeId == 'agent-1' &&
            e.toNodeId == 'end' &&
            e.condition == EdgeCondition.onSuccess,
      ),
      isTrue,
    );
    expect(graphProblem(wf, g), isNull);
  });

  test('runCondition returns null for mixed incoming conditions', () {
    final wf = WorkflowDefinition(
      id: 'wf',
      name: 'c',
      type: 'CHAIN',
      nodes: const [
        WorkflowNode(id: 'start', label: 'Start', nodeType: NodeType.start),
        WorkflowNode(
          id: 'agent-1',
          label: 'A1',
          nodeType: NodeType.worker,
          agentDefinitionId: 'a1',
          positionX: 1,
        ),
        WorkflowNode(
          id: 'agent-2',
          label: 'A2',
          nodeType: NodeType.worker,
          agentDefinitionId: 'a2',
          positionX: 1,
          positionY: 1,
        ),
        WorkflowNode(
          id: 'end',
          label: 'End',
          nodeType: NodeType.end,
          positionX: 2,
        ),
      ],
      edges: const [
        WorkflowEdge(
          id: 'agent-1->end',
          fromNodeId: 'agent-1',
          toNodeId: 'end',
          condition: EdgeCondition.onSuccess,
        ),
        WorkflowEdge(
          id: 'agent-2->end',
          fromNodeId: 'agent-2',
          toNodeId: 'end',
          condition: EdgeCondition.onFailure,
        ),
      ],
    );

    expect(runCondition(wf, 'end'), isNull);
  });
}
