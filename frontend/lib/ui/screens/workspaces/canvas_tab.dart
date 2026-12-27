import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/providers/canvas_providers.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/confirm_dialog.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/canvas_toolbar.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/execution_status_bar.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/live_output_panel.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/node_widget.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/permission_request_banner.dart';
import 'package:loom_ui/ui/screens/workspaces/canvas/workflow_graph_painter.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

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

  Future<void> _handleNewWorkflow(String workspaceId) async {
    final client = ref.read(apiClientProvider);
    var pending = _unlinked;
    if (pending != null && pending.workspaceId != workspaceId) pending = null;

    var step = 'Creating the workflow';
    try {
      if (pending == null) {
        final agent = await _pickAgent();
        if (agent == null || !mounted) return;
        final res = await client.post(
          '/workflows',
          data: {
            'name': 'New Workflow',
            'type': 'CHAIN',
            // Positions are grid units, see WorkflowGraphPainter.getPixelX.
            'nodes': [
              {
                'id': 'start',
                'label': 'Start',
                'nodeType': 'START',
                'positionX': 0.0,
                'positionY': 0.0,
              },
              {
                'id': 'worker',
                'label': 'Agent Node',
                'nodeType': 'WORKER',
                'agentDefinitionId': agent.id,
                'positionX': 1.0,
                'positionY': 0.0,
              },
              {
                'id': 'end',
                'label': 'End',
                'nodeType': 'END',
                'positionX': 2.0,
                'positionY': 0.0,
              },
            ],
            'edges': [
              {
                'id': 'e1',
                'fromNodeId': 'start',
                'toNodeId': 'worker',
                'condition': 'ALWAYS',
              },
              {
                'id': 'e2',
                'fromNodeId': 'worker',
                'toNodeId': 'end',
                'condition': 'ON_SUCCESS',
              },
            ],
          },
        );
        pending = (
          workspaceId: workspaceId,
          workflow: WorkflowDefinition.fromJson(res as Map<String, dynamic>),
        );
        _unlinked = pending;
      }
      step = 'Linking the workflow to this workspace';
      await client.post(
        '/workspaces/$workspaceId/workflows/${pending.workflow.id}',
      );
      _unlinked = null;
      ref.invalidate(workspaceWorkflowsProvider(workspaceId));
      // Ignored by the notifier if a run began while this was pending.
      ref.read(canvasNotifierProvider(workspaceId)).setWorkflow(pending.workflow);
    } catch (e) {
      if (!mounted) return;
      _showMessage(
        _unlinked == null
            ? '$step failed: $e'
            : '$step failed: $e. The workflow was created; press New '
                'Workflow to retry linking it.',
      );
    }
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
        final busy = canvasState.isRunning || canvasState.isStarting;
        // A worker without an agent cannot run.
        final unassigned = activeWorkflow?.nodes.any((n) =>
                n.nodeType == NodeType.worker &&
                (n.agentDefinitionId == null ||
                    n.agentDefinitionId!.isEmpty)) ??
            false;
        // The approval is shown with the node and agent of its own request.
        final permission = pendingPermissions
            .where((r) => r.sessionId == canvasState.activeSessionId)
            .firstOrNull;
        final permissionNode = activeWorkflow?.nodes
            .where((n) => n.id == permission?.nodeId)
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
              isRunning: canvasState.isRunning,
              canRun: activeWorkflow != null && !busy && !unassigned,
              canChangeWorkflow: !busy,
            ),

            // Live Execution Status Bar
            if (canvasState.isRunning)
              ExecutionStatusBar(
                sessionNumber: canvasState.sessionNumber,
                onStop: () => _handleStop(workspaceId),
              ),

            // Permission Request Banner
            if (permission != null)
              PermissionRequestBanner(
                request: permission,
                agentName: agentNames[permissionNode?.agentDefinitionId],
                onAllow: () => _answerPermission(permission, true),
                onDeny: () => _answerPermission(permission, false),
              ),

            // Completion, stop-requested or error banner
            if (canvasState.bannerMessage != null)
              Container(
                padding:
                    const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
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
                      constraints:
                          const BoxConstraints(minWidth: 24, minHeight: 24),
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
                              body: 'No workflow. Create one with New Workflow.',
                              colors: colors,
                            ),
                    )
                  : Stack(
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
                                return SizedBox(
                                  width: 1400,
                                  height: 900,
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
                                          left:
                                              WorkflowGraphPainter.getPixelX(
                                            node.positionX,
                                          ),
                                          top:
                                              WorkflowGraphPainter.getPixelY(
                                            node.positionY,
                                          ),
                                          child: NodeWidget(
                                            node: node,
                                            status: canvasState.nodeStatuses[
                                                    node.id] ??
                                                AgentExecutionStatus.waiting,
                                            agentName: node
                                                        .agentDefinitionId !=
                                                    null
                                                ? agentNames[
                                                    node.agentDefinitionId]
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

                        // Live Output Panel (Slide up bottom panel)
                        if (canvasState.activeNodeId != null)
                          Positioned(
                            left: 0,
                            right: 0,
                            bottom: 0,
                            child: LiveOutputPanel(
                              title: activeWorkflow.nodes
                                      .where((n) =>
                                          n.id == canvasState.activeNodeId)
                                      .firstOrNull
                                      ?.label ??
                                  canvasState.activeNodeId!,
                              subtitle: agentNames[activeWorkflow.nodes
                                  .where((n) =>
                                      n.id == canvasState.activeNodeId)
                                  .firstOrNull
                                  ?.agentDefinitionId],
                              tokens: canvasState.nodeTokens[
                                      canvasState.activeNodeId!] ??
                                  const [],
                              onClose: () => canvasNotifier.selectNode(null),
                            ),
                          ),
                      ],
                    ),
            ),
          ],
        );
      },
    );
  }
}
