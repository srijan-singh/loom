import 'dart:async';
import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/models/supervisor_message.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/services/api_client.dart';

final workspaceWorkflowsProvider = FutureProvider.autoDispose
    .family<List<WorkflowDefinition>, String>((ref, workspaceId) async {
      final raw =
          await ref
                  .watch(apiClientProvider)
                  .get('/workspaces/$workspaceId/workflows')
              as List<dynamic>;
      return raw
          .map((j) => WorkflowDefinition.fromJson(j as Map<String, dynamic>))
          .toList();
    });

/// The supervisor log of a session; refreshed when the engine adds to it.
final supervisorMessagesProvider = FutureProvider.autoDispose
    .family<List<SupervisorMessage>, String>((ref, sessionId) async {
      final raw =
          await ref
                  .watch(apiClientProvider)
                  .get('/sessions/$sessionId/messages')
              as List<dynamic>;
      return raw
          .map((j) => SupervisorMessage.fromJson(j as Map<String, dynamic>))
          .toList();
    });

class CanvasState {
  final String workspaceId;
  final WorkflowDefinition? activeWorkflow;
  final Map<String, AgentExecutionStatus> nodeStatuses;
  final Map<String, List<String>> nodeTokens;
  final String? activeNodeId;
  final SessionStatus? sessionStatus;
  final int sessionNumber;
  final String? activeSessionId;
  final String? bannerMessage;
  final bool isErrorBanner;

  /// A run is being created; set before the first await so Run cannot overlap.
  final bool isStarting;

  const CanvasState({
    required this.workspaceId,
    this.activeWorkflow,
    this.nodeStatuses = const {},
    this.nodeTokens = const {},
    this.activeNodeId,
    this.sessionStatus,
    this.sessionNumber = 1,
    this.activeSessionId,
    this.bannerMessage,
    this.isErrorBanner = false,
    this.isStarting = false,
  });

  bool get isRunning => sessionStatus == SessionStatus.running;

  CanvasState copyWith({
    String? workspaceId,
    WorkflowDefinition? Function()? activeWorkflow,
    Map<String, AgentExecutionStatus>? nodeStatuses,
    Map<String, List<String>>? nodeTokens,
    String? Function()? activeNodeId,
    SessionStatus? Function()? sessionStatus,
    int? sessionNumber,
    String? Function()? activeSessionId,
    String? Function()? bannerMessage,
    bool? isErrorBanner,
    bool? isStarting,
  }) => CanvasState(
    workspaceId: workspaceId ?? this.workspaceId,
    activeWorkflow:
        activeWorkflow != null ? activeWorkflow() : this.activeWorkflow,
    nodeStatuses: nodeStatuses ?? this.nodeStatuses,
    nodeTokens: nodeTokens ?? this.nodeTokens,
    activeNodeId: activeNodeId != null ? activeNodeId() : this.activeNodeId,
    sessionStatus:
        sessionStatus != null ? sessionStatus() : this.sessionStatus,
    sessionNumber: sessionNumber ?? this.sessionNumber,
    activeSessionId:
        activeSessionId != null ? activeSessionId() : this.activeSessionId,
    bannerMessage:
        bannerMessage != null ? bannerMessage() : this.bannerMessage,
    isErrorBanner: isErrorBanner ?? this.isErrorBanner,
    isStarting: isStarting ?? this.isStarting,
  );
}

class CanvasNotifier extends ValueNotifier<CanvasState> {
  final Ref ref;
  final String workspaceId;
  StreamSubscription<WorkflowEvent>? _sub;

  /// A session whose run request failed without a confirmed outcome. The engine
  /// may have accepted it, so Run resumes it instead of creating another one.
  String? _unconfirmedSessionId;

  /// Identifies the latest start; recovery of an older one must not touch state.
  int _startGeneration = 0;

  CanvasNotifier(this.ref, this.workspaceId)
      : super(CanvasState(workspaceId: workspaceId)) {
    _init();
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  void _init() {
    _sub = ref.read(sseServiceProvider).events.listen(_onEvent);

    ref.listen<AsyncValue<List<Session>>>(
      workspaceSessionsProvider(workspaceId),
      (prev, next) => _restoreRunning(),
      fireImmediately: true,
    );

    ref.listen<AsyncValue<List<WorkflowDefinition>>>(
      workspaceWorkflowsProvider(workspaceId),
      (prev, next) {
        final list = next.value;
        if (list != null && list.isNotEmpty) {
          final preferred = _preferredWorkflowId == null
              ? null
              : list.where((w) => w.id == _preferredWorkflowId).firstOrNull;
          if (preferred != null && !isWorkflowBusy) {
            _preferredWorkflowId = null;
            setWorkflow(preferred);
          } else if (value.activeWorkflow == null) {
            final wf = list.first;
            value = value.copyWith(
              activeWorkflow: () => wf,
              nodeStatuses: {
                for (final node in wf.nodes)
                  node.id: AgentExecutionStatus.waiting,
              },
            );
          }
        }
        _restoreRunning();
      },
      fireImmediately: true,
    );
  }

  String? _preferredWorkflowId;

  /// Requests that [workflowId] be selected on the canvas once workflows load
  /// (or immediately if already loaded), unless a run is currently busy.
  void preferWorkflow(String workflowId) {
    _preferredWorkflowId = workflowId;
    final list = ref.read(workspaceWorkflowsProvider(workspaceId)).value;
    if (list == null) return;
    final match = list.where((w) => w.id == workflowId).firstOrNull;
    if (match != null && !isWorkflowBusy) {
      _preferredWorkflowId = null;
      setWorkflow(match);
    }
  }

  /// Adopts the workspace's running session, with its workflow, when the
  /// canvas has none. Node progress then follows the live events.
  void _restoreRunning() {
    if (value.activeSessionId != null || value.isStarting) return;
    final sessions = ref.read(workspaceSessionsProvider(workspaceId)).value;
    if (sessions == null) return;
    value = value.copyWith(sessionNumber: nextSessionNumber(sessions));

    final workflows = ref.read(workspaceWorkflowsProvider(workspaceId)).value;
    if (workflows == null) return;
    // The canvas can only control a run of a workflow linked to the workspace.
    WorkflowDefinition? wf;
    Session? running;
    for (final s in sessions) {
      if (s.status != SessionStatus.running) continue;
      wf = workflows
          .where((w) => w.id == s.workflowDefinitionId)
          .firstOrNull;
      if (wf != null) {
        running = s;
        break;
      }
    }
    final restored = running;
    final restoredWf = wf;
    if (restored == null || restoredWf == null) return;

    value = value.copyWith(
      activeWorkflow: () => restoredWf,
      activeSessionId: () => restored.id,
      sessionStatus: () => SessionStatus.running,
      sessionNumber: sessionNumbers(sessions)[restored.id],
      nodeStatuses: {
        for (final node in restoredWf.nodes)
          node.id: AgentExecutionStatus.waiting,
      },
    );
  }

  void _appendOutput(WorkflowEvent event, String text) {
    final nodeId =
        event.nodeId ?? event.data?['nodeId'] as String? ?? value.activeNodeId;
    if (nodeId == null) return;
    final updatedTokens = Map<String, List<String>>.from(value.nodeTokens);
    updatedTokens[nodeId] = [...?updatedTokens[nodeId], text];
    value = value.copyWith(nodeTokens: updatedTokens);
  }

  void _onEvent(WorkflowEvent event) {
    // Sent on every (re)connection: events may have been missed meanwhile.
    if (event.type == WorkflowEventType.agentPermissionsSync) {
      _syncStatus();
      final activeId = value.activeSessionId;
      if (activeId != null) ref.invalidate(supervisorMessagesProvider(activeId));
      return;
    }

    // Only the session this canvas started or restored is shown and controlled.
    final activeId = value.activeSessionId;
    if (activeId == null || event.sessionId != activeId) return;

    switch (event.type) {
      case WorkflowEventType.supervisorMessage:
        ref.invalidate(supervisorMessagesProvider(activeId));
        break;

      case WorkflowEventType.sessionStarted:
        _unconfirmedSessionId = null;
        final initialStatuses = <String, AgentExecutionStatus>{};
        if (value.activeWorkflow != null) {
          for (final node in value.activeWorkflow!.nodes) {
            initialStatuses[node.id] = AgentExecutionStatus.waiting;
          }
        }
        value = value.copyWith(
          activeSessionId: () => event.sessionId ?? value.activeSessionId,
          sessionStatus: () => SessionStatus.running,
          nodeStatuses: initialStatuses,
          nodeTokens: {},
          bannerMessage: () => null,
          isErrorBanner: false,
        );
        break;

      case WorkflowEventType.nodeWaiting:
        final nodeId = event.nodeId ?? event.data?['nodeId'] as String?;
        if (nodeId != null) {
          final updated =
              Map<String, AgentExecutionStatus>.from(value.nodeStatuses);
          updated[nodeId] = AgentExecutionStatus.waiting;
          value = value.copyWith(nodeStatuses: updated);
        }
        break;

      case WorkflowEventType.nodeQueued:
        final nodeId = event.nodeId ?? event.data?['nodeId'] as String?;
        if (nodeId != null) {
          final updated =
              Map<String, AgentExecutionStatus>.from(value.nodeStatuses);
          updated[nodeId] = AgentExecutionStatus.queued;
          value = value.copyWith(nodeStatuses: updated);
        }
        break;

      case WorkflowEventType.nodeRunning:
        final nodeId = event.nodeId ?? event.data?['nodeId'] as String?;
        if (nodeId != null) {
          final updated =
              Map<String, AgentExecutionStatus>.from(value.nodeStatuses);
          updated[nodeId] = AgentExecutionStatus.running;
          value = value.copyWith(
            nodeStatuses: updated,
            activeNodeId: () => nodeId,
          );
        }
        break;

      case WorkflowEventType.nodeCompleted:
        final nodeId = event.nodeId ?? event.data?['nodeId'] as String?;
        if (nodeId != null) {
          final updated =
              Map<String, AgentExecutionStatus>.from(value.nodeStatuses);
          updated[nodeId] = AgentExecutionStatus.completed;
          value = value.copyWith(nodeStatuses: updated);
        }
        break;

      case WorkflowEventType.nodeFailed:
        final nodeId = event.nodeId ?? event.data?['nodeId'] as String?;
        if (nodeId != null) {
          final updated =
              Map<String, AgentExecutionStatus>.from(value.nodeStatuses);
          updated[nodeId] = AgentExecutionStatus.failed;
          value = value.copyWith(nodeStatuses: updated);
        }
        break;

      case WorkflowEventType.agentToken:
        final token =
            event.data?['token'] as String? ??
            event.data?['text'] as String? ??
            '';
        final nodeId =
            event.nodeId ??
            event.data?['nodeId'] as String? ??
            value.activeNodeId;
        if (nodeId != null && token.isNotEmpty) {
          final updatedTokens =
              Map<String, List<String>>.from(value.nodeTokens);
          final list = List<String>.from(updatedTokens[nodeId] ?? const []);
          list.add(token);
          updatedTokens[nodeId] = list;
          value = value.copyWith(
            nodeTokens: updatedTokens,
            activeNodeId: () => nodeId,
          );
        }
        break;

      case WorkflowEventType.agentToolCall:
        final toolName =
            event.data?['toolName'] as String? ??
            event.data?['name'] as String? ??
            'tool';
        final nodeId =
            event.nodeId ??
            event.data?['nodeId'] as String? ??
            value.activeNodeId;
        if (nodeId != null) {
          final updatedTokens =
              Map<String, List<String>>.from(value.nodeTokens);
          final list = List<String>.from(updatedTokens[nodeId] ?? const []);
          list.add('Calling $toolName ▶\n');
          updatedTokens[nodeId] = list;
          value = value.copyWith(
            nodeTokens: updatedTokens,
            activeNodeId: () => nodeId,
          );
        }
        break;

      case WorkflowEventType.agentToolResult:
        var result = event.data?['result']?.toString() ?? '';
        if (result.length > 200) {
          result = '${result.substring(0, 200)}...';
        }
        final nodeId =
            event.nodeId ??
            event.data?['nodeId'] as String? ??
            value.activeNodeId;
        if (nodeId != null && result.isNotEmpty) {
          final updatedTokens =
              Map<String, List<String>>.from(value.nodeTokens);
          final list = List<String>.from(updatedTokens[nodeId] ?? const []);
          list.add('$result\n');
          updatedTokens[nodeId] = list;
          value = value.copyWith(nodeTokens: updatedTokens);
        }
        break;

      // Every permission decision is part of the node's output, whether the
      // operator or the workflow's auto-approve level made it.
      case WorkflowEventType.agentPermissionRequest:
        _appendOutput(
          event,
          '🔐 Permission requested: ${event.data?['description'] ?? ''}\n',
        );
        break;

      case WorkflowEventType.agentPermissionResolved:
        final decision = event.data?['decision'] as String? ?? '';
        _appendOutput(
          event,
          decision == 'auto'
              ? '🔓 Auto-approved: ${event.data?['description'] ?? ''}\n'
              : 'Permission $decision\n',
        );
        break;

      case WorkflowEventType.agentReportWritten:
        final nodeId =
            event.nodeId ??
            event.data?['nodeId'] as String? ??
            value.activeNodeId;
        if (nodeId != null) {
          final updatedTokens =
              Map<String, List<String>>.from(value.nodeTokens);
          final list = List<String>.from(updatedTokens[nodeId] ?? const []);
          list.add('✓ Report saved\n');
          updatedTokens[nodeId] = list;
          value = value.copyWith(nodeTokens: updatedTokens);
        }
        break;

      case WorkflowEventType.sessionCompleted:
        _finish(SessionStatus.completed);
        break;

      case WorkflowEventType.sessionFailed:
        _finish(
          SessionStatus.failed,
          error: event.data?['error'] as String?,
        );
        break;

      default:
        break;
    }
  }

  void _finish(SessionStatus status, {String? error}) {
    _unconfirmedSessionId = null;
    final ok = status == SessionStatus.completed;
    final title = sessionTitleFor(
      ref.read(workspaceSessionsProvider(workspaceId)).value,
      value.activeSessionId,
      value.sessionNumber,
    );
    value = value.copyWith(
      sessionStatus: () => status,
      bannerMessage: () => ok
          ? '$title completed'
          : '$title failed: '
              '${error ?? 'Session failed'}',
      isErrorBanner: !ok,
    );
  }

  Future<SessionStatus?> _fetchStatus(String sessionId) async {
    try {
      final res =
          await ref.read(apiClientProvider).get('/sessions/$sessionId')
              as Map<String, dynamic>;
      return Session.fromJson(res['session'] as Map<String, dynamic>).status;
    } catch (_) {
      return null;
    }
  }

  /// Reconciles a running canvas with the recorded session status, for runs
  /// that ended while the event stream was down.
  Future<void> _syncStatus() async {
    final id = value.activeSessionId;
    if (id == null || !value.isRunning) return;
    final status = await _fetchStatus(id);
    if (status == null || value.activeSessionId != id || !value.isRunning) {
      return;
    }
    if (status == SessionStatus.completed ||
        status == SessionStatus.failed ||
        status == SessionStatus.partial) {
      _finish(status);
    }
  }

  void _showError(String message) {
    value = value.copyWith(
      bannerMessage: () => message,
      isErrorBanner: true,
    );
  }

  void selectNode(String? nodeId) {
    value = value.copyWith(activeNodeId: () => nodeId);
  }

  /// Whether a run is starting, executing, or awaiting confirmation;
  /// workflow-mutating actions must stay disabled while this is true.
  bool get isWorkflowBusy =>
      value.isRunning || value.isStarting || _unconfirmedSessionId != null;

  /// Ignored while a run is starting, executing or unconfirmed: its workflow
  /// stays shown and this returns false. Output of an earlier run is not
  /// carried over to the new one, nor is its session when the workflow changes.
  bool setWorkflow(WorkflowDefinition workflow) {
    if (isWorkflowBusy) {
      return false;
    }
    final changed = value.activeWorkflow?.id != workflow.id;
    value = value.copyWith(
      activeWorkflow: () => workflow,
      activeSessionId: changed ? () => null : null,
      nodeTokens: {},
      activeNodeId: () => null,
      nodeStatuses: {
        for (final node in workflow.nodes)
          node.id: AgentExecutionStatus.waiting,
      },
    );
    return true;
  }

  /// Shows no workflow. Ignored under the same conditions as [setWorkflow].
  bool clearWorkflow() {
    if (isWorkflowBusy) {
      return false;
    }
    value = value.copyWith(
      activeWorkflow: () => null,
      nodeTokens: {},
      activeNodeId: () => null,
      nodeStatuses: {},
    );
    return true;
  }

  void dismissBanner() {
    value = value.copyWith(bannerMessage: () => null);
  }

  Future<void> startRun({String? prompt}) async {
    final wf = value.activeWorkflow;
    if (wf == null || value.isRunning || value.isStarting) return;
    // Claimed before the first await so overlapping calls cannot start twice.
    final generation = ++_startGeneration;
    value = value.copyWith(isStarting: true, bannerMessage: () => null);

    final client = ref.read(apiClientProvider);
    String? sessionId = _unconfirmedSessionId;
    try {
      if (sessionId == null) {
        final sessions =
            await ref.read(workspaceSessionsProvider(workspaceId).future);
        
        final sessionRes = await client.post(
          '/sessions',
          data: {
            'workspaceId': workspaceId,
            'workflowDefinitionId': wf.id,
          },
        );

        final createdId = sessionRes['id'] as String;
        sessionId = createdId;
        _unconfirmedSessionId = createdId;

        value = value.copyWith(
          activeSessionId: () => createdId,
          sessionStatus: () => SessionStatus.running,
          sessionNumber:
              (sessionRes['number'] as num?)?.toInt() ??
              nextSessionNumber(sessions),
          nodeStatuses: {
            for (final node in wf.nodes) node.id: AgentExecutionStatus.waiting,
          },
          nodeTokens: {},
          activeNodeId: () => null,
          bannerMessage: () => null,
          isErrorBanner: false,
          isStarting: false,
        );
      } else {
        value = value.copyWith(
          sessionStatus: () => SessionStatus.running,
          bannerMessage: () => null,
          isErrorBanner: false,
          isStarting: false,
        );
      }

      await client.post(
        '/sessions/$sessionId/run',
        data: {'prompt': prompt ?? ''},
      );
      _unconfirmedSessionId = null;
    } catch (e) {
      await _startFailed(generation, sessionId, e);
    }
  }

  /// A lost response may hide a run that did start: trust the recorded status.
  /// While it is not conclusive the session stays bound, so no second run is
  /// created; Run resumes it.
  Future<void> _startFailed(
    int generation,
    String? sessionId,
    Object error,
  ) async {
    if (sessionId != null) {
      final status = await _fetchStatus(sessionId);
      if (generation != _startGeneration) return;
      if (status == SessionStatus.running) {
        _unconfirmedSessionId = null;
        value = value.copyWith(isStarting: false);
        return;
      }
      if (status == SessionStatus.completed ||
          status == SessionStatus.failed ||
          status == SessionStatus.partial) {
        value = value.copyWith(isStarting: false);
        _finish(status!);
        return;
      }
      value = value.copyWith(
        isStarting: false,
        sessionStatus: () => null,
      );
      _showError(
        'Could not confirm that the run started: $error. '
        'Press Run to retry this session.',
      );
      return;
    }
    value = value.copyWith(
      isStarting: false,
      activeSessionId: () => null,
      sessionStatus: () => null,
    );
    _showError('Could not start the run: $error');
  }

  Future<void> stopSession(String sessionId) async {
    try {
      await ref.read(apiClientProvider).post('/sessions/$sessionId/stop');
      if (value.activeSessionId == sessionId && value.isRunning) {
        value = value.copyWith(
          bannerMessage: () => 'Stop requested. Waiting for the session to end.',
          isErrorBanner: false,
        );
      }
    } on DioException catch (e) {
      if (value.activeSessionId != sessionId) return;
      if (e.response?.statusCode == 409) {
        final status = await _fetchStatus(sessionId);
        if (value.activeSessionId != sessionId || !value.isRunning) return;
        if (status == SessionStatus.completed ||
            status == SessionStatus.failed ||
            status == SessionStatus.partial) {
          _finish(status!);
        } else {
          _showError(
            'The engine refused to stop this session. It may not have '
            'started yet. Try again shortly.',
          );
        }
      } else {
        _showError('Could not stop the session: ${e.message ?? e}');
      }
    }
  }
}

final canvasNotifierProvider =
    Provider.autoDispose.family<CanvasNotifier, String>((ref, workspaceId) {
  final notifier = CanvasNotifier(ref, workspaceId);
  ref.onDispose(notifier.dispose);
  return notifier;
});
