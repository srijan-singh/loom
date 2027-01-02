import 'dart:math' as math;

import 'package:loom_ui/models/workflow_definition.dart';

/// Nodes and edges of a workflow. Positions are canvas grid units.
typedef WorkflowGraph = ({List<WorkflowNode> nodes, List<WorkflowEdge> edges});

bool _isSupervisor(WorkflowDefinition wf) => wf.type == 'SUPERVISOR';

/// [target], if given, is the edge the new one takes the place of towards
/// [to]: the format it asks of its input, and whether that is checked, stay.
WorkflowEdge _edge(
  String from,
  String to,
  EdgeCondition condition, {
  WorkflowEdge? target,
}) => WorkflowEdge(
  id: '$from->$to',
  fromNodeId: from,
  toNodeId: to,
  condition: condition,
  contract: target?.contract,
  verifyContract: target?.verifyContract ?? false,
);

WorkflowNode _worker(int number, String agentId, double x, double y) =>
    WorkflowNode(
      id: 'agent-$number',
      label: 'Agent $number',
      nodeType: NodeType.worker,
      agentDefinitionId: agentId,
      positionX: x,
      positionY: y,
    );

WorkflowNode _at(WorkflowNode n, {double? x, String? label, String? agentId}) =>
    WorkflowNode(
      id: n.id,
      label: label ?? n.label,
      nodeType: n.nodeType,
      agentDefinitionId: agentId ?? n.agentDefinitionId,
      positionX: x ?? n.positionX,
      positionY: n.positionY,
    );

/// Start, one agent, End.
WorkflowGraph newChainGraph(String agentId) => (
  nodes: [
    const WorkflowNode(id: 'start', label: 'Start', nodeType: NodeType.start),
    _worker(1, agentId, 1, 0),
    const WorkflowNode(
      id: 'end',
      label: 'End',
      nodeType: NodeType.end,
      positionX: 2,
    ),
  ],
  edges: [
    _edge('start', 'agent-1', EdgeCondition.always),
    _edge('agent-1', 'end', EdgeCondition.onSuccess),
  ],
);

/// A supervisor with one worker below it.
WorkflowGraph newSupervisorGraph(String agentId) => (
  nodes: [
    WorkflowNode(
      id: 'supervisor',
      label: 'Supervisor',
      nodeType: NodeType.supervisor,
      agentDefinitionId: agentId,
    ),
    _worker(1, agentId, 0, 1),
  ],
  edges: [_edge('supervisor', 'agent-1', EdgeCondition.always)],
);

/// Where a new chain agent goes relative to the selected node.
enum AgentPlacement { after, branch }

/// Whether an agent can be added as a branch beside [nodeId]: only a worker
/// of a chain has predecessors and successors to share.
bool canBranchFrom(WorkflowDefinition wf, String nodeId) =>
    !_isSupervisor(wf) &&
    wf.nodes.any((n) => n.id == nodeId && n.nodeType == NodeType.worker);

/// Adds a worker running [agentId]. In a chain: right after [afterNodeId]
/// (or before End if that is null or End), or, with [AgentPlacement.branch],
/// beside that worker with the same predecessors and successors. In a
/// supervisor workflow: below the supervisor.
WorkflowGraph addAgent(
  WorkflowDefinition wf,
  String agentId, {
  String? afterNodeId,
  AgentPlacement placement = AgentPlacement.after,
}) {
  var number = 1;
  while (wf.nodes.any((n) => n.id == 'agent-$number')) {
    number++;
  }

  if (_isSupervisor(wf)) {
    final supervisor = wf.nodes.firstWhere(
      (n) => n.nodeType == NodeType.supervisor,
    );
    final workers = wf.nodes.where((n) => n.nodeType == NodeType.worker);
    final y = workers.isEmpty
        ? supervisor.positionY + 1
        : workers.map((n) => n.positionY).reduce(math.max);
    final row = workers.where((n) => n.positionY == y);
    final x = row.isEmpty
        ? supervisor.positionX
        : row.map((n) => n.positionX).reduce(math.max) + 1;
    return (
      nodes: [...wf.nodes, _worker(number, agentId, x, y)],
      edges: [
        ...wf.edges,
        _edge(supervisor.id, 'agent-$number', EdgeCondition.always),
      ],
    );
  }

  final after = wf.nodes
      .where((n) => n.id == afterNodeId && n.nodeType != NodeType.end)
      .firstOrNull;
  if (after != null && placement == AgentPlacement.branch) {
    if (!canBranchFrom(wf, after.id)) {
      throw ArgumentError('cannot branch from ${after.id}');
    }
    final id = 'agent-$number';
    final column = wf.nodes.where((n) => n.positionX == after.positionX);
    final y = column.map((n) => n.positionY).reduce(math.max) + 1;
    return (
      nodes: [...wf.nodes, _worker(number, agentId, after.positionX, y)],
      edges: [
        ...wf.edges,
        for (final e in wf.edges)
          if (e.toNodeId == after.id) _edge(e.fromNodeId, id, e.condition),
        for (final e in wf.edges)
          if (e.fromNodeId == after.id)
            _edge(id, e.toNodeId, e.condition, target: e),
      ],
    );
  }
  if (after != null) {
    final id = 'agent-$number';
    return (
      nodes: [
        for (final n in wf.nodes)
          if (n.positionX > after.positionX) _at(n, x: n.positionX + 1) else n,
        _worker(number, agentId, after.positionX + 1, after.positionY),
      ],
      edges: [
        for (final e in wf.edges)
          if (e.fromNodeId == after.id &&
              e.condition != EdgeCondition.onFailure)
            _edge(id, e.toNodeId, e.condition, target: e)
          else
            e,
        _edge(
          after.id,
          id,
          after.nodeType == NodeType.start
              ? EdgeCondition.always
              : EdgeCondition.onSuccess,
        ),
      ],
    );
  }

  final end = wf.nodes.firstWhere((n) => n.nodeType == NodeType.end);
  return (
    nodes: [
      for (final n in wf.nodes)
        if (n.id == end.id) _at(n, x: n.positionX + 1) else n,
      _worker(number, agentId, end.positionX, end.positionY),
    ],
    edges: [
      for (final e in wf.edges)
        if (e.toNodeId == end.id)
          _edge(e.fromNodeId, 'agent-$number', e.condition)
        else
          e,
      _edge('agent-$number', end.id, EdgeCondition.onSuccess),
    ],
  );
}

/// Removes a worker. In a chain its predecessors are joined to its successors.
WorkflowGraph removeAgent(WorkflowDefinition wf, String nodeId) {
  final removed = wf.nodes.firstWhere((n) => n.id == nodeId);
  var nodes = wf.nodes.where((n) => n.id != nodeId).toList();
  final edges = wf.edges
      .where((e) => e.fromNodeId != nodeId && e.toNodeId != nodeId)
      .toList();

  if (!_isSupervisor(wf)) {
    // Join the neighbours only where the removal leaves one without a
    // path: a node left with no way on, or one left with no way in. A
    // branch beside the removed node keeps the others connected.
    final into = wf.edges.where((e) => e.toNodeId == nodeId).toList();
    final out = wf.edges.where((e) => e.fromNodeId == nodeId).toList();
    bool stranded(WorkflowEdge i) => i.condition == EdgeCondition.onFailure
        ? !edges.any((e) => e.fromNodeId == i.fromNodeId)
        : !edges.any(
            (e) =>
                e.fromNodeId == i.fromNodeId &&
                e.condition != EdgeCondition.onFailure,
          );
    bool unreached(String to) => !edges.any((e) => e.toNodeId == to);
    final joins = [
      for (final i in into)
        for (final o in out)
          if (stranded(i) || unreached(o.toNodeId))
            _edge(i.fromNodeId, o.toNodeId, i.condition, target: o),
    ];
    for (final joined in joins) {
      if (!edges.any((e) => e.id == joined.id)) edges.add(joined);
    }
    // Close the gap if the removed node was alone in its column.
    if (!nodes.any((n) => n.positionX == removed.positionX)) {
      nodes = [
        for (final n in nodes)
          if (n.positionX > removed.positionX)
            _at(n, x: n.positionX - 1)
          else
            n,
      ];
    }
  }
  return (nodes: nodes, edges: edges);
}

EdgeCondition _normalizeCondition(EdgeCondition c) =>
    c == EdgeCondition.onFailure || c == EdgeCondition.always
        ? c
        : EdgeCondition.onSuccess;

/// When [nodeId] runs, from the condition on its incoming edges. Null if
/// that is not editable: in a supervisor workflow, when the node follows
/// Start, which never fails, or when incoming edges have mixed conditions.
EdgeCondition? runCondition(WorkflowDefinition wf, String nodeId) {
  if (_isSupervisor(wf)) return null;
  final into = wf.edges.where((e) => e.toNodeId == nodeId).toList();
  final starts = wf.nodes
      .where((n) => n.nodeType == NodeType.start)
      .map((n) => n.id);
  if (into.isEmpty || into.any((e) => starts.contains(e.fromNodeId))) {
    return null;
  }
  final first = _normalizeCondition(into.first.condition);
  if (into.any((e) => _normalizeCondition(e.condition) != first)) {
    return null;
  }
  return first;
}

bool _fromStart(WorkflowDefinition wf, WorkflowEdge e) =>
    wf.nodes.any((n) => n.id == e.fromNodeId && n.nodeType == NodeType.start);

/// Whether [nodeId] can be given an input format: an agent of a chain that
/// follows another agent (Start hands over the prompt, not a result).
bool canSetContract(WorkflowDefinition wf, String nodeId) =>
    !_isSupervisor(wf) &&
    wf.nodes.any((n) => n.id == nodeId && n.nodeType == NodeType.worker) &&
    wf.edges.any((e) => e.toNodeId == nodeId && !_fromStart(wf, e));

/// The format [nodeId] expects its input in, and whether the previous
/// agents check their result against it. Taken from the first such edge.
({String contract, bool verify}) inputContract(
  WorkflowDefinition wf,
  String nodeId,
) {
  final into = wf.edges.where(
    (e) => e.toNodeId == nodeId && !_fromStart(wf, e),
  );
  final set = into.where((e) => (e.contract ?? '').trim().isNotEmpty);
  if (set.isEmpty) return (contract: '', verify: false);
  return (
    contract: set.first.contract!,
    verify: set.any((e) => e.verifyContract),
  );
}

/// Renames a node, changes the agent it runs and, if [runWhen] is given,
/// when it runs. If [contract] is given (see [canSetContract]) it becomes
/// the format of the node's input, blank clearing it, and [verifyContract]
/// says whether the previous agents check their result against it.
WorkflowGraph editAgent(
  WorkflowDefinition wf,
  String nodeId, {
  required String label,
  required String agentId,
  EdgeCondition? runWhen,
  String? contract,
  bool verifyContract = false,
}) {
  final format = (contract ?? '').trim();
  return (
    nodes: [
      for (final n in wf.nodes)
        if (n.id == nodeId) _at(n, label: label, agentId: agentId) else n,
    ],
    edges: [
      for (final e in wf.edges)
        if (e.toNodeId != nodeId)
          e
        else
          WorkflowEdge(
            id: e.id,
            fromNodeId: e.fromNodeId,
            toNodeId: e.toNodeId,
            condition: runWhen ?? e.condition,
            contract: contract == null || _fromStart(wf, e)
                ? e.contract
                : (format.isEmpty ? null : format),
            verifyContract: contract == null || _fromStart(wf, e)
                ? e.verifyContract
                : format.isNotEmpty && verifyContract,
          ),
    ],
  );
}

/// Why [graph] should not replace [wf]'s graph, or null if it is fine.
/// The engine checks structure; this checks that the workflow can do its job.
String? graphProblem(WorkflowDefinition wf, WorkflowGraph graph) {
  if (_isSupervisor(wf)) {
    return graph.nodes.any((n) => n.nodeType == NodeType.worker)
        ? null
        : 'A supervisor workflow needs at least one agent.';
  }
  final start = graph.nodes.where((n) => n.nodeType == NodeType.start);
  final end = graph.nodes.where((n) => n.nodeType == NodeType.end);
  if (start.isEmpty || end.isEmpty) return null;
  // Follow only the routes taken when every agent succeeds.
  final reached = {start.first.id};
  final queue = [start.first.id];
  while (queue.isNotEmpty) {
    final from = queue.removeLast();
    for (final e in graph.edges) {
      if (e.fromNodeId == from &&
          e.condition != EdgeCondition.onFailure &&
          reached.add(e.toNodeId)) {
        queue.add(e.toNodeId);
      }
    }
  }
  return reached.contains(end.first.id)
      ? null
      : 'End can only be reached through a failure route, so the workflow '
            'could never complete. Let at least one path run on success.';
}
