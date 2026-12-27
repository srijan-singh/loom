import 'dart:async';
import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/providers/permission_providers.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/services/api_client.dart';

final workspaceWorkflowsProvider = FutureProvider.autoDispose
    .family<List<WorkflowDefinition>, String>((ref, workspaceId) async {
      try {
        final raw =
            await ref
                    .watch(apiClientProvider)
                    .get('/workspaces/$workspaceId/workflows')
                as List<dynamic>;
        return raw
            .map((j) => WorkflowDefinition.fromJson(j as Map<String, dynamic>))
            .toList();
      } catch (_) {
        return const [];
      }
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
  final PermissionRequest? pendingPermission;
  final String? bannerMessage;
  final bool isErrorBanner;

  const CanvasState({
    required this.workspaceId,
    this.activeWorkflow,
    this.nodeStatuses = const {},
    this.nodeTokens = const {},
    this.activeNodeId,
    this.sessionStatus,
    this.sessionNumber = 1,
    this.activeSessionId,
    this.pendingPermission,
    this.bannerMessage,
    this.isErrorBanner = false,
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
    PermissionRequest? Function()? pendingPermission,
    String? Function()? bannerMessage,
    bool? isErrorBanner,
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
    pendingPermission:
        pendingPermission != null
            ? pendingPermission()
            : this.pendingPermission,
    bannerMessage:
        bannerMessage != null ? bannerMessage() : this.bannerMessage,
    isErrorBanner: isErrorBanner ?? this.isErrorBanner,
  );
}

class CanvasNotifier extends ValueNotifier<CanvasState> {
  final Ref ref;
  final String workspaceId;
  StreamSubscription<WorkflowEvent>? _sub;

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

    final sessions = ref.read(workspaceSessionsProvider(workspaceId)).value;
    final count = sessions?.length ?? 0;

    value = value.copyWith(sessionNumber: count + 1);

    ref.listen<AsyncValue<List<WorkflowDefinition>>>(
      workspaceWorkflowsProvider(workspaceId),
      (prev, next) {
        if (value.activeWorkflow == null &&
            next.value != null &&
            next.value!.isNotEmpty) {
          final wf = next.value!.first;
          value = value.copyWith(
            activeWorkflow: () => wf,
            nodeStatuses: {
              for (final node in wf.nodes)
                node.id: AgentExecutionStatus.waiting,
            },
          );
        }
      },
      fireImmediately: true,
    );
  }

  void _onEvent(WorkflowEvent event) {
    final activeId = value.activeSessionId;
    if (activeId != null &&
        event.sessionId != null &&
        event.sessionId != activeId) {
      return;
    }

    switch (event.type) {
      case WorkflowEventType.sessionStarted:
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

      case WorkflowEventType.agentPermissionRequest:
        final requestId = event.data?['requestId'] as String?;
        final desc =
            event.data?['description'] as String? ??
            'The agent requests permission';
        final nodeId = event.nodeId ?? event.data?['nodeId'] as String?;
        final sessionId = event.sessionId ?? value.activeSessionId;
        if (requestId != null && sessionId != null) {
          value = value.copyWith(
            pendingPermission: () => PermissionRequest(
              sessionId: sessionId,
              requestId: requestId,
              nodeId: nodeId,
              description: desc,
            ),
          );
        }
        break;

      case WorkflowEventType.agentPermissionResolved:
        final requestId = event.data?['requestId'] as String?;
        if (requestId != null &&
            value.pendingPermission?.requestId == requestId) {
          value = value.copyWith(pendingPermission: () => null);
        }
        break;

      case WorkflowEventType.sessionCompleted:
        value = value.copyWith(
          sessionStatus: () => SessionStatus.completed,
          bannerMessage: () => 'Session #${value.sessionNumber} completed',
          isErrorBanner: false,
        );
        break;

      case WorkflowEventType.sessionFailed:
        final err = event.data?['error'] as String? ?? 'Session failed';
        value = value.copyWith(
          sessionStatus: () => SessionStatus.failed,
          bannerMessage: () => 'Session #${value.sessionNumber} failed: $err',
          isErrorBanner: true,
        );
        break;

      default:
        break;
    }
  }

  void selectNode(String? nodeId) {
    value = value.copyWith(activeNodeId: () => nodeId);
  }

  void setWorkflow(WorkflowDefinition workflow) {
    value = value.copyWith(
      activeWorkflow: () => workflow,
      nodeStatuses: {
        for (final node in workflow.nodes)
          node.id: AgentExecutionStatus.waiting,
      },
    );
  }

  void dismissBanner() {
    value = value.copyWith(bannerMessage: () => null);
  }

  Future<void> startRun({String? prompt}) async {
    final wf = value.activeWorkflow;
    if (wf == null) return;

    final client = ref.read(apiClientProvider);
    final sessions =
        await ref.read(workspaceSessionsProvider(workspaceId).future);
    final nextSessionNumber = sessions.length + 1;

    final sessionRes = await client.post(
      '/sessions',
      data: {
        'workspaceId': workspaceId,
        'workflowDefinitionId': wf.id,
      },
    );

    final sessionId = sessionRes['id'] as String;

    final initialStatuses = <String, AgentExecutionStatus>{
      for (final node in wf.nodes) node.id: AgentExecutionStatus.waiting,
    };

    value = value.copyWith(
      activeSessionId: () => sessionId,
      sessionStatus: () => SessionStatus.running,
      sessionNumber: nextSessionNumber,
      nodeStatuses: initialStatuses,
      nodeTokens: {},
      activeNodeId: () => null,
      bannerMessage: () => null,
      isErrorBanner: false,
    );

    await client.post(
      '/sessions/$sessionId/run',
      data: {'prompt': prompt ?? ''},
    );
  }

  Future<void> stopSession() async {
    final sessionId = value.activeSessionId;
    if (sessionId == null) return;
    try {
      await ref.read(apiClientProvider).post('/sessions/$sessionId/stop');
    } on DioException {
      // Handled by SSE or fallback
    }
  }

  Future<void> resolvePermission({required bool allow}) async {
    final perm = value.pendingPermission;
    if (perm == null) return;
    try {
      await ref.read(apiClientProvider).resolvePermission(
            perm.sessionId,
            perm.requestId,
            allow: allow,
          );
    } catch (_) {}
    value = value.copyWith(pendingPermission: () => null);
  }
}

final canvasNotifierProvider =
    Provider.autoDispose.family<CanvasNotifier, String>((ref, workspaceId) {
  final notifier = CanvasNotifier(ref, workspaceId);
  ref.onDispose(notifier.dispose);
  return notifier;
});
