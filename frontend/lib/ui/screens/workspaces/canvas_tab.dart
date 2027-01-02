import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/utils/workflow_editor.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/providers/canvas_providers.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/confirm_dialog.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/canvas_toolbar.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/edit_dialogs.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/execution_status_bar.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/live_output_panel.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/node_widget.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/supervisor_dialog.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/supervisor_log.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/permission_request_banner.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/workflow_graph_painter.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// What a workflow's agents may do without asking; keys are what the engine
/// reads from the workflow's `metadata.autoApprove`.
const _autoApproveLabels = {
  'ask': 'Ask every time',
  'read': 'Reads',
  'write': 'Reads + edits',
  'commands': 'Reads, edits + commands',
};

String _autoApproveLabel(Object? value) {
  if (value is String) {
    final key = value.trim().toLowerCase();
    return _autoApproveLabels[key] ?? _autoApproveLabels['ask']!;
  }
  return _autoApproveLabels['ask']!;
}

class CanvasTab extends ConsumerStatefulWidget {
  final String? workspaceId;

  const CanvasTab({this.workspaceId, super.key});

  @override
  ConsumerState<CanvasTab> createState() => _CanvasTabState();
}

class _CanvasTabState extends ConsumerState<CanvasTab>
    with SingleTickerProviderStateMixin {
  late final AnimationController _animController;

  /// A workflow created but not yet linked to its workspace, kept so a retry
  /// resumes with it instead of creating another one.
  ({String workspaceId, WorkflowDefinition workflow})? _unlinked;

  /// Copies created but not yet linked, by the id of the workflow copied, so
  /// a retried Duplicate links the existing copy.
  final Map<String, ({String workspaceId, WorkflowDefinition workflow})>
  _unlinkedCopies = {};

  /// Graphs to return to with Undo, latest last, per workflow id.
  final Map<String, List<WorkflowGraph>> _undo = {};

  bool _isMutating = false;

  @override
  void initState() {
    super.initState();
    _animController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 2000),
    );
  }

  @override
  void dispose() {
    _animController.dispose();
    super.dispose();
  }

  Future<void> _handleStop(String workspaceId) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    // The session the operator saw when asking is the one that gets stopped.
    final sessionId = notifier.value.activeSessionId;
    if (sessionId == null) return;
    final confirmed = await ConfirmDialog.show(
      context,
      title: 'Stop this session?',
      message:
          'This will abort the running agent and mark the session as failed.',
      confirmLabel: 'Stop',
      isDestructive: true,
    );
    if (!confirmed || !mounted) return;
    if (notifier.value.activeSessionId != sessionId) return;
    notifier.stopSession(sessionId);
  }

  void _showMessage(String message) {
    ScaffoldMessenger.maybeOf(context)
        ?.showSnackBar(SnackBar(content: Text(message)));
  }

  /// The request stays queued on failure, so Allow and Deny can be retried.
  Future<void> _answerPermission(PermissionRequest request, bool allow) async {
    try {
      await ref
          .read(pendingPermissionsProvider.notifier)
          .resolve(request, allow: allow);
    } catch (e) {
      if (mounted) _showMessage('Could not send the decision: $e');
    }
  }

  Future<AgentDefinition?> _pickAgent() async {
    final List<AgentDefinition> agents;
    try {
      agents = await ref.read(agentsProvider.future);
    } catch (e) {
      _showMessage('Could not load agents: $e');
      return null;
    }
    if (!mounted) return null;
    if (agents.isEmpty) {
      _showMessage('Create an agent first, then add a workflow.');
      return null;
    }
    return showDialog<AgentDefinition>(
      context: context,
      builder: (context) => SimpleDialog(
        title: const Text('Agent for the new workflow'),
        children: [
          for (final agent in agents)
            SimpleDialogOption(
              onPressed: () => Navigator.of(context).pop(agent),
              child: Text(agent.name),
            ),
        ],
      ),
    );
  }

  Future<String?> _pickType() {
    Widget option(BuildContext context, String type, String name, String hint) {
      return SimpleDialogOption(
        onPressed: () => Navigator.of(context).pop(type),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(name),
            Text(hint, style: Theme.of(context).textTheme.bodySmall),
          ],
        ),
      );
    }

    return showDialog<String>(
      context: context,
      builder: (context) => SimpleDialog(
        title: const Text('Workflow type'),
        children: [
          option(context, 'CHAIN', 'Chain', 'Agents run one after another.'),
          option(
            context,
            'SUPERVISOR',
            'Supervisor',
            'A supervisor agent directs worker agents.',
          ),
        ],
      ),
    );
  }

  bool _isBusy(CanvasNotifier notifier) =>
      notifier.isWorkflowBusy || _isMutating;

  /// Saves [body] (fields of the workflow to change) and shows the result.
  /// Returns whether it was saved.
  Future<bool> _saveWorkflow(
    String workspaceId,
    WorkflowDefinition workflow,
    Map<String, dynamic> body,
    String failure,
  ) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    if (_isBusy(notifier)) return false;
    setState(() => _isMutating = true);
    try {
      final res = await ref
          .read(apiClientProvider)
          .put('/workflows/${workflow.id}', data: body);
      final updated = WorkflowDefinition.fromJson(res as Map<String, dynamic>);
      ref.invalidate(workspaceWorkflowsProvider(workspaceId));
      if (notifier.value.activeWorkflow?.id == workflow.id) {
        if (!notifier.setWorkflow(updated)) {
          if (mounted) _showMessage('$failure: a run is in progress');
          return false;
        }
      }
      return true;
    } catch (e) {
      if (mounted) _showMessage('$failure: $e');
      return false;
    } finally {
      _isMutating = false;
      if (mounted) setState(() {});
    }
  }

  Map<String, dynamic> _graphBody(WorkflowGraph graph) => {
    'nodes': [for (final n in graph.nodes) n.toJson()],
    'edges': [for (final e in graph.edges) e.toJson()],
  };

  /// Saves [graph] after checking it, and remembers the old graph for Undo.
  Future<void> _saveGraph(
    String workspaceId,
    WorkflowDefinition workflow,
    WorkflowGraph graph,
    String failure,
  ) async {
    final problem = graphProblem(workflow, graph);
    if (problem != null) {
      _showMessage('$failure: $problem');
      return;
    }
    final saved = await _saveWorkflow(
      workspaceId,
      workflow,
      _graphBody(graph),
      failure,
    );
    if (!saved || !mounted) return;
    setState(() {
      final stack = _undo.putIfAbsent(workflow.id, () => []);
      stack.add((nodes: workflow.nodes, edges: workflow.edges));
      if (stack.length > 20) stack.removeAt(0);
    });
  }

  Future<void> _handleUndo(String workspaceId) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    final workflow = notifier.value.activeWorkflow;
    final stack = workflow == null ? null : _undo[workflow.id];
    if (workflow == null || stack == null || stack.isEmpty) return;
    if (_isBusy(notifier)) return;
    final saved = await _saveWorkflow(
      workspaceId,
      workflow,
      _graphBody(stack.last),
      'Could not undo',
    );
    if (saved && mounted) setState(stack.removeLast);
  }

  Future<void> _handleAddAgent(String workspaceId) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    final List<AgentDefinition> agents;
    try {
      agents = await ref.read(agentsProvider.future);
    } catch (e) {
      _showMessage('Could not load agents: $e');
      return;
    }
    if (!mounted) return;
    if (agents.isEmpty) {
      _showMessage('Create an agent first, then add it to a workflow.');
      return;
    }
    final state = notifier.value;
    final selected = state.activeWorkflow?.nodes
        .where((n) => n.id == state.activeNodeId)
        .firstOrNull;
    final chosen = await addAgentDialog(
      context,
      agents: agents,
      selectedLabel: selected == null || selected.nodeType == NodeType.end
          ? null
          : (selected.label.isEmpty ? selected.id : selected.label),
      canBranch:
          selected != null &&
          state.activeWorkflow != null &&
          canBranchFrom(state.activeWorkflow!, selected.id),
      isSupervisor: state.activeWorkflow?.type == 'SUPERVISOR',
    );
    final workflow = notifier.value.activeWorkflow;
    if (chosen == null || workflow == null || !mounted || _isBusy(notifier)) {
      return;
    }
    if (workflow.id != state.activeWorkflow?.id) return;
    await _saveGraph(
      workspaceId,
      workflow,
      addAgent(
        workflow,
        chosen.agentId,
        afterNodeId: selected?.id,
        placement: chosen.placement,
      ),
      'Could not add the agent',
    );
  }

  Future<void> _handleRemoveAgent(String workspaceId) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    final workflow = notifier.value.activeWorkflow;
    final node = _selectedWorker(notifier.value);
    if (workflow == null || node == null) return;
    final confirmed = await ConfirmDialog.show(
      context,
      title: 'Remove ${node.label.isEmpty ? node.id : node.label}?',
      message: 'This removes the agent from the workflow.',
      confirmLabel: 'Remove',
      isDestructive: true,
    );
    if (!confirmed || !mounted || _isBusy(notifier)) return;
    if (notifier.value.activeWorkflow?.id != workflow.id) return;
    await _saveGraph(
      workspaceId,
      workflow,
      removeAgent(workflow, node.id),
      'Could not remove the agent',
    );
  }

  Future<void> _handleEditAgent(String workspaceId) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    final workflow = notifier.value.activeWorkflow;
    final node = _selectedAgentNode(notifier.value);
    if (workflow == null || node == null) return;
    final List<AgentDefinition> agents;
    try {
      agents = await ref.read(agentsProvider.future);
    } catch (e) {
      _showMessage('Could not load agents: $e');
      return;
    }
    if (!mounted) return;
    final format = inputContract(workflow, node.id);
    final edited = await editAgentNode(
      context,
      label: node.label,
      agentId: node.agentDefinitionId,
      agents: agents,
      runWhen: runCondition(workflow, node.id),
      contract: canSetContract(workflow, node.id) ? format.contract : null,
      verifyContract: format.verify,
    );
    if (edited == null || !mounted || _isBusy(notifier)) return;
    if (notifier.value.activeWorkflow?.id != workflow.id) return;
    // The dialog shows one combined value; if the operator left it alone, the
    // edges keep the contract and check each of them has.
    final contractChanged =
        (edited.contract ?? '').trim() != format.contract.trim() ||
        edited.verifyContract != format.verify;
    await _saveGraph(
      workspaceId,
      workflow,
      editAgent(
        workflow,
        node.id,
        label: edited.label,
        agentId: edited.agentId,
        runWhen: edited.runWhen,
        contract: contractChanged ? edited.contract : null,
        verifyContract: edited.verifyContract,
      ),
      'Could not update the agent',
    );
  }

  Future<void> _handleRenameWorkflow(String workspaceId) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    final workflow = notifier.value.activeWorkflow;
    if (workflow == null) return;
    final name = await promptName(
      context,
      title: 'Rename workflow',
      initial: workflow.name,
    );
    if (name == null || !mounted || _isBusy(notifier)) return;
    if (notifier.value.activeWorkflow?.id != workflow.id) return;
    await _saveWorkflow(workspaceId, workflow, {
      'name': name,
    }, 'Could not rename the workflow');
  }

  Future<void> _handleDeleteWorkflow(String workspaceId) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    final workflow = notifier.value.activeWorkflow;
    if (workflow == null || _isBusy(notifier)) return;
    final confirmed = await ConfirmDialog.show(
      context,
      title: 'Delete ${workflow.name}?',
      message:
          'Also deletes its sessions, with their git branches and worktrees.',
      confirmLabel: 'Delete',
      isDestructive: true,
    );
    if (!confirmed || !mounted || _isBusy(notifier)) return;
    setState(() => _isMutating = true);
    try {
      final summary = await deleteWorkflow(
        ProviderScope.containerOf(context, listen: false),
        workflow.id,
        workflow.name,
        (branches) async =>
            mounted && await ConfirmDialog.discardUnmerged(context, branches),
      );
      if (mounted) _showMessage(summary);
    } catch (e) {
      if (mounted) _showMessage('Could not delete the workflow: $e');
      _isMutating = false;
      if (mounted) setState(() {});
      return;
    }
    try {
      _undo.remove(workflow.id);
      _unlinkedCopies.removeWhere((_, u) => u.workflow.id == workflow.id);
      if (notifier.value.activeWorkflow?.id == workflow.id) {
        notifier.clearWorkflow();
      }
      ref.invalidate(workspaceSessionsProvider(workspaceId));
      try {
        final remaining = (await ref.refresh(
          workspaceWorkflowsProvider(workspaceId).future,
        )).where((w) => w.id != workflow.id);
        if (remaining.isEmpty) {
          notifier.clearWorkflow();
        } else {
          notifier.setWorkflow(remaining.first);
        }
      } catch (e) {
        notifier.clearWorkflow();
        if (mounted) {
          _showMessage('Workflow deleted, but could not refresh list: $e');
        }
      }
    } finally {
      _isMutating = false;
      if (mounted) setState(() {});
    }
  }

  /// The selected node, if it runs an agent (a worker or the supervisor).
  WorkflowNode? _selectedAgentNode(CanvasState state) => state
      .activeWorkflow
      ?.nodes
      .where(
        (n) =>
            n.id == state.activeNodeId &&
            (n.nodeType == NodeType.worker ||
                n.nodeType == NodeType.supervisor),
      )
      .firstOrNull;

  /// The selected node, if it is a worker.
  WorkflowNode? _selectedWorker(CanvasState state) => state
      .activeWorkflow
      ?.nodes
      .where((n) => n.id == state.activeNodeId && n.nodeType == NodeType.worker)
      .firstOrNull;

  /// Creates a workflow and links it to the workspace: a new one, or a copy
  /// of [copyOf].
  Future<void> _handleNewWorkflow(
    String workspaceId, {
    WorkflowDefinition? copyOf,
  }) async {
    final notifier = ref.read(canvasNotifierProvider(workspaceId));
    if (_isBusy(notifier)) return;
    final client = ref.read(apiClientProvider);
    var pending = copyOf == null ? _unlinked : _unlinkedCopies[copyOf.id];
    if (pending != null && pending.workspaceId != workspaceId) pending = null;

    Map<String, dynamic>? body;
    if (pending == null) {
      if (copyOf != null) {
        body = {
          'name': '${copyOf.name} (copy)',
          'type': copyOf.type,
          if (copyOf.metadata != null) 'metadata': copyOf.metadata,
          ..._graphBody((nodes: copyOf.nodes, edges: copyOf.edges)),
        };
      } else {
        final type = await _pickType();
        if (type == null || !mounted || _isBusy(notifier)) return;
        final agent = await _pickAgent();
        if (agent == null || !mounted || _isBusy(notifier)) return;
        final graph = type == 'SUPERVISOR'
            ? newSupervisorGraph(agent.id)
            : newChainGraph(agent.id);
        body = {
          'name': type == 'SUPERVISOR'
              ? 'New Supervisor Workflow'
              : 'New Chain Workflow',
          'type': type,
          ..._graphBody(graph),
        };
      }
    }

    setState(() => _isMutating = true);
    var step = 'Creating the workflow';
    var createdUnlinked = false;
    try {
      if (pending == null) {
        final res = await client.post('/workflows', data: body);
        pending = (
          workspaceId: workspaceId,
          workflow: WorkflowDefinition.fromJson(res as Map<String, dynamic>),
        );
        if (copyOf == null) {
          _unlinked = pending;
        } else {
          _unlinkedCopies[copyOf.id] = pending;
        }
      }
      createdUnlinked = true;
      step = 'Linking the workflow to this workspace';
      await client.post(
        '/workspaces/$workspaceId/workflows/${pending.workflow.id}',
      );
      if (copyOf == null) {
        _unlinked = null;
      } else {
        _unlinkedCopies.remove(copyOf.id);
      }
      createdUnlinked = false;
      ref.invalidate(workspaceWorkflowsProvider(workspaceId));
      // Ignored by the notifier if a run began while this was pending.
      notifier.setWorkflow(pending.workflow);
    } catch (e) {
      if (!mounted) return;
      _showMessage(
        !createdUnlinked
            ? '$step failed: $e'
            : '$step failed: $e. The workflow was created; press '
                  '${copyOf == null ? 'New Workflow' : 'Duplicate'} to retry '
                  'linking it.',
      );
    } finally {
      _isMutating = false;
      if (mounted) setState(() {});
    }
  }

  /// Saves how much the workflow's agents may do without asking; the engine
  /// reads it when a session starts, so it applies to the next session.
  Future<void> _handleAutoApprove(
    String workspaceId,
    WorkflowDefinition workflow,
    String level,
  ) => _saveWorkflow(workspaceId, workflow, {
    'metadata': {...?workflow.metadata, 'autoApprove': level},
  }, 'Could not update auto-approve');

  /// Saves what the supervisor supervises and enforces; like auto-approve,
  /// the engine reads it when a session starts.
  Future<void> _handleSupervisor(
    String workspaceId,
    WorkflowDefinition workflow,
  ) async {
    final charter = await editSupervisorCharter(
      context,
      workflow.metadata?['supervisor'] as Map<String, dynamic>?,
    );
    if (charter == null || !mounted) return;
    await _saveWorkflow(workspaceId, workflow, {
      'metadata': {...?workflow.metadata, 'supervisor': charter},
    }, 'Could not update the supervisor');
  }

  @override
  Widget build(BuildContext context) {
    final workspaceId = widget.workspaceId;
    if (workspaceId == null) {
      return const Padding(
        padding: EdgeInsets.all(28),
        child: EmptyState(
          icon: Icons.account_tree_rounded,
          headline: 'Canvas',
          body: 'No workspace selected.',
        ),
      );
    }

    final colors = LoomColors.of(context);
    final canvasNotifier = ref.watch(canvasNotifierProvider(workspaceId));
    final agentNames = ref.watch(agentNamesProvider);
    final workflowsAsync = ref.watch(workspaceWorkflowsProvider(workspaceId));
    final availableWorkflows = workflowsAsync.value ?? const [];
    final pendingPermissions = ref.watch(pendingPermissionsProvider);

    return ListenableBuilder(
      listenable: canvasNotifier,
      builder: (context, _) {
        final canvasState = canvasNotifier.value;
        final activeWorkflow = canvasState.activeWorkflow;
        final busy = _isBusy(canvasNotifier);
        final runBusy =
            canvasState.isRunning || canvasState.isStarting || _isMutating;
        // A worker without an agent cannot run.
        final unassigned =
            activeWorkflow?.nodes.any(
              (n) =>
                  n.nodeType == NodeType.worker &&
                  (n.agentDefinitionId == null || n.agentDefinitionId!.isEmpty),
            ) ??
            false;
        final permission = pendingPermissions
            .where((r) => r.sessionId == canvasState.activeSessionId)
            .firstOrNull;

        if (canvasState.isRunning) {
          if (!_animController.isAnimating) {
            _animController.repeat();
          }
        } else {
          if (_animController.isAnimating) {
            _animController.stop();
          }
        }

        return Column(
          children: [
            // Top Toolbar
            CanvasToolbar(
              activeWorkflow: activeWorkflow,
              availableWorkflows: availableWorkflows,
              onSelectWorkflow: (wf) => canvasNotifier.setWorkflow(wf),
              onRun: () => canvasNotifier.startRun(),
              onStop: () => _handleStop(workspaceId),
              onNewWorkflow: () => _handleNewWorkflow(workspaceId),
              onRenameWorkflow: () => _handleRenameWorkflow(workspaceId),
              onDeleteWorkflow: () => _handleDeleteWorkflow(workspaceId),
              onDuplicateWorkflow: () =>
                  _handleNewWorkflow(workspaceId, copyOf: activeWorkflow),
              onLoadTemplate: () =>
                  context.go('${Routes.workspaces}/$workspaceId/templates'),
              isRunning: canvasState.isRunning,
              canRun: activeWorkflow != null && !runBusy && !unassigned,
              canChangeWorkflow: !busy,
            ),

            // Edit the graph: add, edit and remove agents, undo.
            if (activeWorkflow != null)
              Container(
                width: double.infinity,
                padding: const EdgeInsets.symmetric(
                  horizontal: 16,
                  vertical: 6,
                ),
                decoration: BoxDecoration(
                  color: colors.surface,
                  border: Border(bottom: BorderSide(color: colors.line)),
                ),
                // A row, scrolling sideways in a narrow window: buttons in a
                // Wrap would stretch to the full width.
                child: SingleChildScrollView(
                  scrollDirection: Axis.horizontal,
                  child: Row(
                    children: [
                      LoomButton(
                        label: 'Add Agent',
                        compact: true,
                        variant: LoomButtonVariant.secondary,
                        icon: const Icon(
                          Icons.person_add_alt_1_outlined,
                          size: 14,
                        ),
                        onPressed: busy
                            ? null
                            : () => _handleAddAgent(workspaceId),
                      ),
                      const SizedBox(width: 6),
                      LoomButton(
                        label: 'Edit Agent',
                        compact: true,
                        variant: LoomButtonVariant.secondary,
                        icon: const Icon(Icons.edit_outlined, size: 14),
                        onPressed:
                            busy || _selectedAgentNode(canvasState) == null
                            ? null
                            : () => _handleEditAgent(workspaceId),
                      ),
                      const SizedBox(width: 6),
                      Tooltip(
                        message: _selectedWorker(canvasState) != null
                            ? 'Remove the selected agent'
                            : 'Select an agent on the canvas to '
                                  'remove it',
                        child: LoomButton(
                          label: 'Remove Agent',
                          compact: true,
                          variant: LoomButtonVariant.secondary,
                          icon: const Icon(
                            Icons.person_remove_outlined,
                            size: 14,
                          ),
                          onPressed:
                              busy || _selectedWorker(canvasState) == null
                              ? null
                              : () => _handleRemoveAgent(workspaceId),
                        ),
                      ),
                      const SizedBox(width: 6),
                      LoomButton(
                        label: 'Undo',
                        compact: true,
                        variant: LoomButtonVariant.secondary,
                        icon: const Icon(Icons.undo_rounded, size: 14),
                        onPressed:
                            busy ||
                                (_undo[activeWorkflow.id] ?? const []).isEmpty
                            ? null
                            : () => _handleUndo(workspaceId),
                      ),
                      const SizedBox(width: 16),
                      if (activeWorkflow.type == 'SUPERVISOR') ...[
                        LoomButton(
                          label: 'Supervisor rules',
                          compact: true,
                          variant: LoomButtonVariant.secondary,
                          icon: const Icon(Icons.policy_outlined, size: 14),
                          onPressed: busy || canvasState.isRunning
                              ? null
                              : () => _handleSupervisor(
                                  workspaceId,
                                  activeWorkflow,
                                ),
                        ),
                        const SizedBox(width: 16),
                      ],
                      // MapEntry, not String: other menus here are
                      // PopupMenuButton<String> and tests find them by type.
                      PopupMenuButton<MapEntry<String, String>>(
                        tooltip: 'What agents may do without asking',
                        enabled: !busy && !canvasState.isRunning,
                        onSelected: (level) => _handleAutoApprove(
                          workspaceId,
                          activeWorkflow,
                          level.key,
                        ),
                        itemBuilder: (_) => [
                          for (final e in _autoApproveLabels.entries)
                            PopupMenuItem(value: e, child: Text(e.value)),
                        ],
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Text(
                              'Auto-approve: ${_autoApproveLabel(activeWorkflow.metadata?['autoApprove'])}',
                              style: TextStyle(fontSize: 12, color: colors.ink),
                            ),
                            const Icon(Icons.arrow_drop_down, size: 18),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
              ),

            // Live Execution Status Bar
            if (canvasState.isRunning)
              ExecutionStatusBar(
                title: sessionTitleFor(
                  ref.watch(workspaceSessionsProvider(workspaceId)).value,
                  canvasState.activeSessionId,
                  canvasState.sessionNumber,
                ),
                onStop: () => _handleStop(workspaceId),
              ),

            // Completion, stop-requested or error banner
            if (canvasState.bannerMessage != null)
              Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 16,
                  vertical: 8,
                ),
                color: canvasState.isErrorBanner
                    ? colors.dangerTint
                    : colors.successTint,
                child: Row(
                  children: [
                    Icon(
                      canvasState.isErrorBanner
                          ? Icons.error_outline_rounded
                          : Icons.check_circle_outline_rounded,
                      size: 16,
                      color: canvasState.isErrorBanner
                          ? colors.danger
                          : colors.success,
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        canvasState.bannerMessage!,
                        style: TextStyle(
                          fontSize: 13,
                          fontWeight: FontWeight.w500,
                          color: canvasState.isErrorBanner
                              ? colors.danger
                              : colors.success,
                        ),
                      ),
                    ),
                    IconButton(
                      icon: Icon(
                        Icons.close_rounded,
                        size: 16,
                        color: canvasState.isErrorBanner
                            ? colors.danger
                            : colors.success,
                      ),
                      padding: EdgeInsets.zero,
                      constraints: const BoxConstraints(
                        minWidth: 24,
                        minHeight: 24,
                      ),
                      onPressed: () => canvasNotifier.dismissBanner(),
                    ),
                  ],
                ),
              ),

            // Main Canvas Body
            Expanded(
              child: activeWorkflow == null
                  ? Padding(
                      padding: const EdgeInsets.all(28),
                      child: workflowsAsync.hasError
                          ? EmptyState(
                              icon: Icons.error_outline_rounded,
                              headline: 'Could not load workflows',
                              body: 'The engine did not answer.',
                              actionLabel: 'Retry',
                              onAction: () => ref.invalidate(
                                workspaceWorkflowsProvider(workspaceId),
                              ),
                              colors: colors,
                            )
                          : EmptyState(
                              icon: Icons.account_tree_rounded,
                              headline: 'No workflow',
                              body:
                                  'No workflow. Create one with New Workflow.',
                              colors: colors,
                            ),
                    )
                  : LayoutBuilder(
                      builder: (context, constraints) => Stack(
                        children: [
                          // Pannable / Zoomable Graph Canvas
                          Positioned.fill(
                            child: InteractiveViewer(
                              boundaryMargin: const EdgeInsets.all(600),
                              minScale: 0.3,
                              maxScale: 2.5,
                              constrained: false,
                              child: AnimatedBuilder(
                                animation: _animController,
                                builder: (context, _) {
                                  var maxRight = 0.0;
                                  var maxBottom = 0.0;
                                  for (final node in activeWorkflow.nodes) {
                                    final right =
                                        WorkflowGraphPainter.getPixelX(
                                          node.positionX,
                                        ) +
                                        WorkflowGraphPainter.nodeWidth;
                                    final bottom =
                                        WorkflowGraphPainter.getPixelY(
                                          node.positionY,
                                        ) +
                                        WorkflowGraphPainter.nodeHeight;
                                    if (right > maxRight) maxRight = right;
                                    if (bottom > maxBottom) maxBottom = bottom;
                                  }
                                  final canvasWidth = math.max(
                                    1400.0,
                                    maxRight + 60.0,
                                  );
                                  final canvasHeight = math.max(
                                    900.0,
                                    maxBottom + 80.0,
                                  );
                                  return SizedBox(
                                    width: canvasWidth,
                                    height: canvasHeight,
                                    child: Stack(
                                      children: [
                                        // CustomPainter for edges
                                        Positioned.fill(
                                          child: CustomPaint(
                                            painter: WorkflowGraphPainter(
                                              nodes: activeWorkflow.nodes,
                                              edges: activeWorkflow.edges,
                                              nodeStatuses:
                                                  canvasState.nodeStatuses,
                                              colors: colors,
                                              animationProgress:
                                                  _animController.value,
                                            ),
                                          ),
                                        ),
                                        // Positioned Node Cards
                                        for (final node in activeWorkflow.nodes)
                                          Positioned(
                                            left: WorkflowGraphPainter.getPixelX(
                                              node.positionX,
                                            ),
                                            top: WorkflowGraphPainter.getPixelY(
                                              node.positionY,
                                            ),
                                            child: NodeWidget(
                                              node: node,
                                              status:
                                                  canvasState.nodeStatuses[node
                                                      .id] ??
                                                  AgentExecutionStatus.waiting,
                                              agentName:
                                                  node.agentDefinitionId != null
                                                  ? agentNames[node
                                                        .agentDefinitionId]
                                                  : null,
                                              isSelected:
                                                  canvasState.activeNodeId ==
                                                  node.id,
                                              onTap: () => canvasNotifier
                                                  .selectNode(node.id),
                                            ),
                                          ),
                                      ],
                                    ),
                                  );
                                },
                              ),
                            ),
                          ),

                          // Bottom panel: the agent's pending request, answered
                          // live, above its output.
                          Positioned(
                            left: 0,
                            right: 0,
                            bottom: 0,
                            child: ConstrainedBox(
                              constraints: BoxConstraints(
                                maxHeight: constraints.maxHeight,
                              ),
                              child: Column(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  if (permission != null)
                                    PermissionRequestBanner(
                                      request: permission,
                                      onAllow: () =>
                                          _answerPermission(permission, true),
                                      onDeny: () =>
                                          _answerPermission(permission, false),
                                    ),
                                  if (activeWorkflow.type == 'SUPERVISOR' &&
                                      canvasState.activeSessionId != null)
                                    SupervisorLogPanel(
                                      sessionId: canvasState.activeSessionId!,
                                      running: canvasState.isRunning,
                                      workers: {
                                        for (final n in activeWorkflow.nodes)
                                          if (n.nodeType == NodeType.worker)
                                            n.id: n.label,
                                      },
                                      names: {
                                        for (final n in activeWorkflow.nodes)
                                          n.id: n.label,
                                      },
                                    ),
                                  if (canvasState.activeNodeId != null)
                                    Flexible(
                                      child: LiveOutputPanel(
                                        title:
                                            activeWorkflow.nodes
                                                .where(
                                                  (n) =>
                                                      n.id ==
                                                      canvasState.activeNodeId,
                                                )
                                                .firstOrNull
                                                ?.label ??
                                            canvasState.activeNodeId!,
                                        subtitle:
                                            agentNames[activeWorkflow.nodes
                                                .where(
                                                  (n) =>
                                                      n.id ==
                                                      canvasState.activeNodeId,
                                                )
                                                .firstOrNull
                                                ?.agentDefinitionId],
                                        tokens:
                                            canvasState.nodeTokens[canvasState
                                                .activeNodeId!] ??
                                            const [],
                                        onClose: () =>
                                            canvasNotifier.selectNode(null),
                                      ),
                                    ),
                                ],
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
            ),
          ],
        );
      },
    );
  }
}
