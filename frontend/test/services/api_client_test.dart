import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:dio/dio.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/services/engine_process_service.dart';

class MockHttpClientAdapter implements HttpClientAdapter {
  Future<ResponseBody> Function(RequestOptions options)? handler;

  @override
  Future<ResponseBody> fetch(
    RequestOptions options,
    Stream<Uint8List>? requestStream,
    Future<void>? cancelFuture,
  ) async {
    if (handler != null) {
      return handler!(options);
    }
    throw UnimplementedError('No handler set for MockHttpClientAdapter');
  }

  @override
  void close({bool force = false}) {}
}

ResponseBody jsonResponse(dynamic data, {int statusCode = 200}) {
  return ResponseBody.fromString(
    jsonEncode(data),
    statusCode,
    headers: {
      Headers.contentTypeHeader: [Headers.jsonContentType],
    },
  );
}

class FakeApiClient extends ApiClient {
  FakeApiClient() : super(EngineProcessService());

  List<dynamic> agentsData = [];

  bool shouldThrow = false;
  Completer<List<dynamic>>? agentsCompleter;

  AgentDefinition? createdAgent;
  AgentDefinition? updatedAgent;
  String? deletedAgentId;

  @override
  Future<List<dynamic>> getAgents() {
    if (shouldThrow) throw Exception('Agents fetch error');
    if (agentsCompleter != null) return agentsCompleter!.future;
    return Future.value(agentsData);
  }

  @override
  Future<AgentDefinition> createAgent(AgentDefinition agent) async {
    if (shouldThrow) throw Exception('Create agent error');
    createdAgent = agent;
    return agent;
  }

  @override
  Future<AgentDefinition> updateAgent(String id, AgentDefinition agent) async {
    if (shouldThrow) throw Exception('Update agent error');
    updatedAgent = agent;
    return agent;
  }

  @override
  Future<void> deleteAgent(String id) async {
    if (shouldThrow) throw Exception('Delete agent error');
    deletedAgentId = id;
  }
}

void main() {
  group('ApiClient CRUD Endpoints', () {
    late Dio dio;
    late MockHttpClientAdapter mockAdapter;
    late EngineProcessService engine;
    late ApiClient client;

    setUp(() {
      dio = Dio();
      mockAdapter = MockHttpClientAdapter();
      dio.httpClientAdapter = mockAdapter;
      engine = EngineProcessService();
      client = ApiClient(engine, dio: dio);
    });

    test('createAgent, updateAgent, and deleteAgent interact with /agents routes correctly', () async {
      const agent = AgentDefinition(
        id: 'agent-1',
        name: 'Research Agent',
        roleDescription: 'Researches topics',
        createdAt: 100,
        updatedAt: 200,
      );

      // GET /agents/{id}
      mockAdapter.handler = (options) async {
        expect(options.method, 'GET');
        expect(options.path, 'http://127.0.0.1:7070/agents/agent-1');
        return jsonResponse(agent.toJson());
      };
      final fetched = await client.getAgent('agent-1');
      expect(fetched.id, 'agent-1');
      expect(fetched.name, 'Research Agent');

      // POST /agents
      mockAdapter.handler = (options) async {
        expect(options.method, 'POST');
        expect(options.path, 'http://127.0.0.1:7070/agents');
        final data = options.data as Map<String, dynamic>;
        expect(data['name'], 'Research Agent');
        return jsonResponse(agent.toJson(), statusCode: 201);
      };
      final created = await client.createAgent(agent);
      expect(created.id, 'agent-1');

      // PUT /agents/{id}
      final updatedAgent = agent.copyWith(name: 'Updated Agent');
      mockAdapter.handler = (options) async {
        expect(options.method, 'PUT');
        expect(options.path, 'http://127.0.0.1:7070/agents/agent-1');
        final data = options.data as Map<String, dynamic>;
        expect(data['name'], 'Updated Agent');
        return jsonResponse(updatedAgent.toJson());
      };
      final updated = await client.updateAgent('agent-1', updatedAgent);
      expect(updated.name, 'Updated Agent');

      // DELETE /agents/{id}
      mockAdapter.handler = (options) async {
        expect(options.method, 'DELETE');
        expect(options.path, 'http://127.0.0.1:7070/agents/agent-1');
        return jsonResponse(null, statusCode: 204);
      };
      await expectLater(client.deleteAgent('agent-1'), completes);
    });
  });

  group('Riverpod Library Providers State Transitions', () {
    group('agentsProvider', () {
      test('transitions from Loading -> Data and handles mutations', () async {
        final fakeClient = FakeApiClient();
        fakeClient.agentsCompleter = Completer<List<dynamic>>();

        final container = ProviderContainer(
          overrides: [apiClientProvider.overrideWithValue(fakeClient)],
        );
        addTearDown(container.dispose);

        expect(
          container.read(agentsProvider),
          isA<AsyncLoading<List<AgentDefinition>>>(),
        );

        fakeClient.agentsCompleter!.complete([
          {
            'id': 'agent-1',
            'name': 'Agent One',
            'roleDescription': 'Role',
            'createdAt': 100,
            'updatedAt': 100,
          },
        ]);

        final data = await container.read(agentsProvider.future);
        expect(data.length, 1);
        expect(data.first.id, 'agent-1');
        expect(container.read(agentsProvider).value, data);

        // Test createAgent
        const newAgent = AgentDefinition(
          id: 'agent-2',
          name: 'Agent Two',
          createdAt: 200,
          updatedAt: 200,
        );
        fakeClient.agentsCompleter = null;
        fakeClient.agentsData = [
          {
            'id': 'agent-1',
            'name': 'Agent One',
            'roleDescription': 'Role',
            'createdAt': 100,
            'updatedAt': 100,
          },
          newAgent.toJson(),
        ];

        final created = await container
            .read(agentsProvider.notifier)
            .createAgent(newAgent);
        expect(created.id, 'agent-2');
        expect(fakeClient.createdAgent?.id, 'agent-2');

        final refreshed = await container.read(agentsProvider.future);
        expect(refreshed.length, 2);

        // Test updateAgent
        final updatedAgent = newAgent.copyWith(name: 'Agent Two Updated');
        fakeClient.agentsData = [
          {
            'id': 'agent-1',
            'name': 'Agent One',
            'roleDescription': 'Role',
            'createdAt': 100,
            'updatedAt': 100,
          },
          updatedAgent.toJson(),
        ];
        final updated = await container
            .read(agentsProvider.notifier)
            .updateAgent('agent-2', updatedAgent);
        expect(updated.name, 'Agent Two Updated');
        expect(fakeClient.updatedAgent?.name, 'Agent Two Updated');

        // Test deleteAgent
        fakeClient.agentsData = [
          {
            'id': 'agent-1',
            'name': 'Agent One',
            'roleDescription': 'Role',
            'createdAt': 100,
            'updatedAt': 100,
          },
        ];
        await container.read(agentsProvider.notifier).deleteAgent('agent-2');
        expect(fakeClient.deletedAgentId, 'agent-2');

        final afterDelete = await container.read(agentsProvider.future);
        expect(afterDelete.length, 1);
      });

      test('transitions from Loading -> Error when ApiClient throws', () async {
        final fakeClient = FakeApiClient();
        fakeClient.shouldThrow = true;

        final container = ProviderContainer(
          overrides: [apiClientProvider.overrideWithValue(fakeClient)],
          retry: (_, _) => null,
        );
        addTearDown(container.dispose);

        await expectLater(
          container.read(agentsProvider.future),
          throwsA(isA<Exception>()),
        );
        expect(
          container.read(agentsProvider),
          isA<AsyncError<List<AgentDefinition>>>(),
        );
      });
    });
  });
}
