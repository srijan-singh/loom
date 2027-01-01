import 'package:dio/dio.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/agent_capabilities.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/models/workflow_template.dart';
import 'package:loom_ui/services/engine_process_service.dart';

enum AgentConnectionState { connecting, connected, failed }

/// The engine's coding-agent connection, as reported on `GET /health`.
class AgentStatus {
  final AgentConnectionState state;

  /// Agent name and version; set when [state] is connected.
  final String? version;

  /// Why the connection failed; set when [state] is failed.
  final String? error;

  const AgentStatus(this.state, {this.version, this.error});

  factory AgentStatus.fromJson(Map<String, dynamic> json) => AgentStatus(
    switch (json['state']) {
      'connected' => AgentConnectionState.connected,
      'failed' => AgentConnectionState.failed,
      _ => AgentConnectionState.connecting,
    },
    version: json['version'] as String?,
    error: json['error'] as String?,
  );
}

enum EngineState { starting, running, unreachable }

/// Thin Dio wrapper that injects the per-launch token on every request.
///
/// Base URL is resolved from [EngineProcessService] at call time, allowing the
/// app to be constructed before the engine subprocess is fully up.
class ApiClient {
  /// Default when running the engine manually during development.
  static const _devUrl = String.fromEnvironment(
    'LOOM_ENGINE_URL',
    defaultValue: 'http://127.0.0.1:7070',
  );

  /// Injected at build time via `--dart-define=LOOM_TOKEN=<value>`.
  /// Used when Flutter is not managing the engine subprocess itself.
  static const _devToken = String.fromEnvironment('LOOM_TOKEN');

  final Dio _dio;
  final EngineProcessService _engine;

  ApiClient(this._engine, {Dio? dio})
    : _dio =
          dio ??
          Dio(
            BaseOptions(
              connectTimeout: const Duration(seconds: 3),
              receiveTimeout: const Duration(seconds: 30),
            ),
          );

  String get _baseUrl {
    final port = _engine.port;
    return port != null ? 'http://127.0.0.1:$port' : _devUrl;
  }

  String? get _token {
    final fromProcess = _engine.token;
    if (fromProcess != null) return fromProcess;
    if (_devToken.isNotEmpty) return _devToken;
    return null;
  }

  Options get _opts =>
      Options(headers: {if (_token != null) 'X-Loom-Token': _token});

  // ---------------------------------------------------------------------------
  // Generic helpers
  // ---------------------------------------------------------------------------

  Future<dynamic> get(String path, {Map<String, dynamic>? queryParameters}) =>
      _dio
          .get(
            '$_baseUrl$path',
            queryParameters: queryParameters,
            options: _opts,
          )
          .then((r) => r.data);

  Future<dynamic> post(String path, {dynamic data}) => _dio
      .post('$_baseUrl$path', data: data, options: _opts)
      .then((r) => r.data);

  Future<dynamic> put(String path, {dynamic data}) => _dio
      .put('$_baseUrl$path', data: data, options: _opts)
      .then((r) => r.data);

  Future<dynamic> patch(String path, {dynamic data}) => _dio
      .patch('$_baseUrl$path', data: data, options: _opts)
      .then((r) => r.data);

  Future<dynamic> delete(String path) =>
      _dio.delete('$_baseUrl$path', options: _opts).then((r) => r.data);

  // ---------------------------------------------------------------------------
  // Domain helpers used by providers
  // ---------------------------------------------------------------------------

  Future<List<dynamic>> getAgents() =>
      get('/agents').then((d) => d as List<dynamic>);

  Future<AgentDefinition> getAgent(String id) =>
      get('/agents/$id')
          .then((d) => AgentDefinition.fromJson(d as Map<String, dynamic>));

  Future<AgentDefinition> createAgent(AgentDefinition agent) => post(
    '/agents',
    data: agent.toJson(),
  ).then((d) => AgentDefinition.fromJson(d as Map<String, dynamic>));

  Future<AgentDefinition> updateAgent(String id, AgentDefinition agent) => put(
    '/agents/$id',
    data: agent.toJson(),
  ).then((d) => AgentDefinition.fromJson(d as Map<String, dynamic>));

  Future<void> deleteAgent(String id) => delete('/agents/$id').then((_) {});

  /// Deletes finished sessions last active more than [days] days ago. Returns
  /// `deleted`, `keptKnowledge`, `keptSessions` and `leftover` (see the
  /// engine's prune route).
  Future<Map<String, dynamic>> pruneSessions(int days) =>
      post('/sessions/prune', data: {'olderThanDays': days})
          .then((d) => d as Map<String, dynamic>);

  /// Answers a pending agent permission request. Throws a [DioException]
  /// (404 when the request is no longer pending).
  Future<void> resolvePermission(
    String sessionId,
    String requestId, {
    required bool allow,
  }) => post(
    '/sessions/$sessionId/permissions/$requestId/'
    '${allow ? 'allow' : 'deny'}',
  ).then((_) {});

  // ---------------------------------------------------------------------------
  // Agent
  // ---------------------------------------------------------------------------

  /// The engine's agent connection, or `null` when it was started without an agent.
  Future<AgentStatus?> getAgentStatus() async {
    final health = await get('/health') as Map<String, dynamic>;
    final agent = health['agent'];
    return agent is Map<String, dynamic> ? AgentStatus.fromJson(agent) : null;
  }

  // ---------------------------------------------------------------------------
  // Capabilities & Templates
  // ---------------------------------------------------------------------------

  Future<AgentCapabilities> getAgentCapabilities() async {
    final raw = await get('/agent/capabilities') as Map<String, dynamic>;
    return AgentCapabilities.fromJson(raw);
  }

  Future<List<WorkflowTemplate>> getTemplates() async {
    final raw = await get('/templates') as List<dynamic>;
    return raw
        .whereType<Map<String, dynamic>>()
        .map(WorkflowTemplate.fromJson)
        .toList();
  }

  Future<WorkflowDefinition> applyTemplate(
    String templateId,
    String workspaceId, {
    List<String> capabilities = const [],
  }) async {
    final raw =
        await post(
              '/templates/$templateId/apply',
              data: {
                'workspaceId': workspaceId,
                'userContext': {'capabilities': capabilities},
              },
            )
            as Map<String, dynamic>;
    return WorkflowDefinition.fromJson(raw);
  }
}

// ---------------------------------------------------------------------------
// Riverpod providers
// ---------------------------------------------------------------------------

final engineProcessServiceProvider = Provider<EngineProcessService>(
  (ref) => EngineProcessService(),
);

final apiClientProvider = Provider<ApiClient>(
  (ref) => ApiClient(ref.watch(engineProcessServiceProvider)),
);

/// Polls the engine health endpoint and exposes [EngineState].
/// Checks immediately on first listen, then waits 5 s between each check.
final engineStateProvider = StreamProvider.autoDispose<EngineState>((
  ref,
) async* {
  final client = ref.watch(apiClientProvider);
  final engine = ref.watch(engineProcessServiceProvider);

  // If the engine process hasn't announced its port yet, we're still starting
  // (unless start() already failed, in which case we're unreachable).
  if (engine.port == null) {
    yield engine.startFailed ? EngineState.unreachable : EngineState.starting;
  }

  // Check immediately, then every 5 s.
  while (true) {
    try {
      await client.get('/health');
      yield EngineState.running;
    } catch (_) {
      yield engine.startFailed || engine.port != null
          ? EngineState.unreachable
          : EngineState.starting;
    }
    await Future.delayed(const Duration(seconds: 5));
  }
});
