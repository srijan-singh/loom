import 'package:dio/dio.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/sse_service.dart';

/// An agent step waiting for the operator to allow or deny it.
class PermissionRequest {
  final String sessionId;
  final String requestId;
  final String? nodeId;
  final String description;

  const PermissionRequest({
    required this.sessionId,
    required this.requestId,
    this.nodeId,
    required this.description,
  });
}

final sseServiceProvider = Provider<SseService>((ref) {
  final service = SseService(ref.watch(engineProcessServiceProvider));
  ref.onDispose(service.dispose);
  return service;
});

/// Permission requests the engine is blocked on, oldest first. Entries leave
/// the list when answered here or when the engine reports them resolved
/// (answered elsewhere, expired or cancelled).
class PendingPermissions extends Notifier<List<PermissionRequest>> {
  @override
  List<PermissionRequest> build() {
    final sub = ref.watch(sseServiceProvider).events.listen(_onEvent);
    ref.onDispose(sub.cancel);
    return const [];
  }

  void _onEvent(WorkflowEvent event) {
    if (event.type == WorkflowEventType.agentPermissionsSync) {
      _sync(event.data?['requests']);
      return;
    }
    final data = event.data;
    final requestId = data?['requestId'] as String?;
    final sessionId = event.sessionId;
    if (requestId == null) return;
    if (event.type == WorkflowEventType.agentPermissionRequest &&
        sessionId != null) {
      if (state.any((r) => r.requestId == requestId)) return;
      state = [
        ...state,
        PermissionRequest(
          sessionId: sessionId,
          requestId: requestId,
          nodeId: data?['nodeId'] as String?,
          description: data?['description'] as String? ??
              'The agent requests permission',
        ),
      ];
    } else if (event.type == WorkflowEventType.agentPermissionResolved) {
      _remove(requestId);
    }
  }

  /// Replaces the queue with the engine's pending requests, sent on every
  /// (re)connection: requests answered while disconnected leave the queue and
  /// requests the desktop never saw join it. Known requests keep their place.
  void _sync(Object? requests) {
    if (requests is! List) return;
    final pending = <String, PermissionRequest>{};
    for (final entry in requests) {
      if (entry is! Map<String, dynamic>) continue;
      final requestId = entry['requestId'] as String?;
      final sessionId = entry['sessionId'] as String?;
      if (requestId == null || sessionId == null) continue;
      pending[requestId] = PermissionRequest(
        sessionId: sessionId,
        requestId: requestId,
        nodeId: entry['nodeId'] as String?,
        description:
            entry['description'] as String? ?? 'The agent requests permission',
      );
    }
    state = [
      for (final known in state)
        if (pending.containsKey(known.requestId)) known,
      for (final request in pending.values)
        if (!state.any((known) => known.requestId == request.requestId))
          request,
    ];
  }

  /// Sends the decision. The request stays listed if the engine could not be
  /// reached, so the operator can retry; a 404 means it is no longer pending.
  Future<void> resolve(PermissionRequest request, {required bool allow}) async {
    try {
      await ref
          .read(apiClientProvider)
          .resolvePermission(request.sessionId, request.requestId,
              allow: allow);
    } on DioException catch (e) {
      if (e.response?.statusCode != 404) rethrow;
    }
    _remove(request.requestId);
  }

  void _remove(String requestId) {
    state = state.where((r) => r.requestId != requestId).toList();
  }
}

final pendingPermissionsProvider =
    NotifierProvider<PendingPermissions, List<PermissionRequest>>(
  PendingPermissions.new,
);
