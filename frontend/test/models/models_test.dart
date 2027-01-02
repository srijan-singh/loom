import 'package:flutter_test/flutter_test.dart';
import 'package:loom_ui/models/agent_capabilities.dart';
import 'package:loom_ui/models/workflow_template.dart';

import 'package:loom_ui/models/agent_definition.dart';
import 'package:loom_ui/models/session.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/models/workflow_event.dart';
import 'package:loom_ui/models/workspace.dart';

void main() {
  group('Model serialization and deserialization', () {
    test('AgentDefinition.fromJson parses correctly', () {
      final json = {
        'id': 'agent-1',
        'name': 'Code Reviewer',
        'roleDescription': 'Reviews pull requests',
        'createdAt': 1700000000000,
        'updatedAt': 1700000050000,
      };

      final agent = AgentDefinition.fromJson(json);

      expect(agent.id, 'agent-1');
      expect(agent.name, 'Code Reviewer');
      expect(agent.roleDescription, 'Reviews pull requests');
      expect(agent.createdAt, 1700000000000);
      expect(agent.updatedAt, 1700000050000);
    });

    test('AgentDefinition.fromJson handles nulls', () {
      final json = {
        'id': 'agent-2',
        'name': 'Tester',
        'roleDescription': null,
        'createdAt': 1700000000000,
        'updatedAt': 1700000050000,
      };

      final agent = AgentDefinition.fromJson(json);
      expect(agent.id, 'agent-2');
      expect(agent.roleDescription, '');
    });

    test('Session.fromJson accepts a deleted workflow', () {
      final session = Session.fromJson({
        'id': 'session-3',
        'workspaceId': 'ws-1',
        'workflowDefinitionId': null,
        'status': 'COMPLETED',
        'startedAt': 1700000000000,
      });
      expect(session.workflowDefinitionId, isNull);
    });

    test('Session.fromJson handles different status values', () {
      final jsonCompleted = {
        'id': 'session-1',
        'workspaceId': 'ws-1',
        'workflowDefinitionId': 'wf-1',
        'status': 'COMPLETED',
        'startedAt': 1700000000000,
        'completedAt': 1700000060000,
        'agentCount': 3,
        'branch': 'loom/session-session-1',
      };
      final sessionCompleted = Session.fromJson(jsonCompleted);
      expect(sessionCompleted.status, SessionStatus.completed);
      expect(sessionCompleted.branch, 'loom/session-session-1');
      expect(sessionCompleted.agentCount, 3);
      expect(sessionCompleted.completedAt, 1700000060000);

      final jsonRunning = {
        'id': 'session-2',
        'workspaceId': 'ws-1',
        'workflowDefinitionId': 'wf-1',
        'status': 'RUNNING',
        'startedAt': 1700000000000,
      };
      expect(Session.fromJson(jsonRunning).status, SessionStatus.running);
      expect(Session.fromJson(jsonRunning).branch, isNull);

      final jsonFailed = {
        'id': 'session-3',
        'workspaceId': 'ws-1',
        'workflowDefinitionId': 'wf-1',
        'status': 'FAILED',
        'startedAt': 1700000000000,
      };
      expect(Session.fromJson(jsonFailed).status, SessionStatus.failed);

      final jsonPartial = {
        'id': 'session-4',
        'workspaceId': 'ws-1',
        'workflowDefinitionId': 'wf-1',
        'status': 'PARTIAL',
        'startedAt': 1700000000000,
      };
      expect(Session.fromJson(jsonPartial).status, SessionStatus.partial);
    });

    test('Workspace.fromJson parses correctly', () {
      final json = {
        'id': 'ws-1',
        'name': 'Main Workspace',
        'description': 'Dev workspace',
        'createdAt': 1700000000000,
        'updatedAt': 1700000050000,
      };
      final ws = Workspace.fromJson(json);
      expect(ws.id, 'ws-1');
      expect(ws.name, 'Main Workspace');
      expect(ws.description, 'Dev workspace');
    });

    test('WorkflowEvent.fromJson parses correctly', () {
      final json = {
        'eventType': 'AGENT_TOKEN',
        'sessionId': 'session-1',
        'nodeId': 'node-1',
        'agentExecutionId': 'exec-1',
        'timestamp': 1700000000000,
        'data': {'token': 'Hello'},
      };
      final event = WorkflowEvent.fromJson(json);
      expect(event.sessionId, 'session-1');
      expect(event.nodeId, 'node-1');
      expect(event.agentExecutionId, 'exec-1');
      expect(event.type, WorkflowEventType.agentToken);
      expect(event.data?['token'], 'Hello');
    });
  });

  group('Model defaults, toJson and copyWith', () {
    test('AgentDefinition.fromJson, toJson and copyWith work', () {
      final agent = AgentDefinition.fromJson({
        'id': 'a',
        'name': 'A',
        'createdAt': 1,
        'updatedAt': 2,
      });
      expect(agent.toJson(), {
        'id': 'a',
        'name': 'A',
        'roleDescription': '',
        'guardrails': '',
        'model': '',
        'suggestedTools': [],
        'createdAt': 1,
        'updatedAt': 2,
      });
      final copy = agent.copyWith(name: 'B');
      expect(copy.name, 'B');
      expect(copy.updatedAt, 2);
    });

    test('WorkflowDefinition, WorkflowNode, WorkflowEdge toJson and fromJson', () {
      final json = {
        'id': 'wf-test',
        'name': 'Test Workflow',
        'type': 'CHAIN',
        'nodes': [
          {
            'id': 'n1',
            'label': 'Start',
            'nodeType': 'START',
            'positionX': 0.0,
            'positionY': 0.0,
          },
          {
            'id': 'n2',
            'label': 'Worker',
            'nodeType': 'WORKER',
            'agentDefinitionId': 'ag-1',
            'positionX': 1.0,
            'positionY': 0.0,
          },
        ],
        'edges': [
          {
            'id': 'e1',
            'fromNodeId': 'n1',
            'toNodeId': 'n2',
            'condition': 'ALWAYS',
          },
        ],
        'createdAt': 100,
        'updatedAt': 200,
      };

      final wf = WorkflowDefinition.fromJson(json);
      expect(wf.id, 'wf-test');
      expect(wf.nodes.length, 2);
      expect(wf.nodes[0].nodeType, NodeType.start);
      expect(wf.nodes[1].agentDefinitionId, 'ag-1');
      expect(wf.edges.length, 1);
      expect(wf.edges[0].condition, EdgeCondition.always);
      expect(wf.edges[0].contract, isNull);
      expect(wf.edges[0].verifyContract, isFalse);

      final contracted = WorkflowEdge.fromJson({
        ...(json['edges'] as List).first as Map<String, dynamic>,
        'contract': 'JSON',
        'verifyContract': true,
      });
      expect(contracted.toJson()['contract'], 'JSON');
      expect(contracted.toJson()['verifyContract'], true);

      final outJson = wf.toJson();
      expect(outJson['name'], 'Test Workflow');
      expect(outJson['nodes'], isA<List>());

      final copied = wf.copyWith(name: 'Updated Name');
      expect(copied.name, 'Updated Name');
      expect(copied.nodes.length, 2);
    });

    test('AgentCapabilities fromJson handles live engine JSON and nulls', () {
      final live = AgentCapabilities.fromJson({
        'agent': 'opencode',
        'source': 'cli',
        'mcpServers': [
          {'name': 'github', 'status': 'connected'},
          {'name': 'figma', 'status': 'disabled'},
        ],
        'commands': [
          {'name': 'review', 'description': null},
        ],
      });
      expect(live.agent, 'opencode');
      expect(live.source, CapabilitySource.cli);
      expect(live.isUnknown, isFalse);
      expect(live.capabilityNames, ['GITHUB', 'REVIEW']);
      expect(live.commands.single.description, isNull);
      expect(live.checkRequirement('GITHUB|JIRA'), RequirementStatus.met);
      expect(live.checkRequirement('FIGMA|CANVA'), RequirementStatus.missing);
      expect(live.checkRequirement('REVIEW'), RequirementStatus.met);

      final acpOnly = AgentCapabilities.fromJson({
        'agent': 'other',
        'source': 'acp',
        'mcpServers': [],
        'commands': [
          {'name': 'review', 'description': 'Review'},
        ],
      });
      expect(acpOnly.checkRequirement('REVIEW'), RequirementStatus.met);
      expect(acpOnly.checkRequirement('GITHUB|JIRA'), RequirementStatus.unknown);

      final unknown = AgentCapabilities.fromJson({
        'agent': null,
        'source': 'unknown',
        'mcpServers': null,
        'commands': null,
      });
      expect(unknown.agent, 'unknown');
      expect(unknown.isUnknown, isTrue);
      expect(unknown.mcpServers, isEmpty);
      expect(unknown.commands, isEmpty);
      expect(unknown.checkRequirement('GITHUB|JIRA'), RequirementStatus.unknown);
    });

    test('AgentCapabilities from the HTTP API can confirm a missing server', () {
      final http = AgentCapabilities.fromJson({
        'agent': 'opencode',
        'source': 'http',
        'mcpServers': [
          {'name': 'github', 'status': 'connected'},
        ],
        'commands': [],
      });
      expect(http.source, CapabilitySource.http);
      expect(http.isUnknown, isFalse);
      expect(http.checkRequirement('GITHUB'), RequirementStatus.met);
      expect(http.checkRequirement('JIRA'), RequirementStatus.missing);
    });

    test('unavailable MCP statuses are not capabilities', () {
      for (final source in ['cli', 'http']) {
        final caps = AgentCapabilities.fromJson({
          'agent': 'opencode',
          'source': source,
          'mcpServers': [
            {'name': 'github', 'status': 'failed'},
            {'name': 'jira', 'status': 'needs_auth'},
            {'name': 'canva', 'status': 'needs_client_registration'},
            {'name': 'figma', 'status': 'disabled'},
            {'name': 'slack', 'status': 'connected'},
          ],
          'commands': [],
        });
        expect(caps.capabilityNames, ['SLACK']);
        expect(caps.checkRequirement('GITHUB|JIRA'), RequirementStatus.missing);
        expect(caps.checkRequirement('FIGMA|CANVA'), RequirementStatus.missing);
        expect(caps.checkRequirement('SLACK'), RequirementStatus.met);
      }
    });

    test('WorkflowTemplate fromJson handles real engine JSON and nulls', () {
      final t = WorkflowTemplate.fromJson({
        'id': 'ux-designer',
        'name': 'UX Designer',
        'description': null,
        'icon': null,
        'requiredCapabilities': ['GITHUB|JIRA', 'FIGMA|CANVA'],
        'workflowType': null,
      });
      expect(t.id, 'ux-designer');
      expect(t.name, 'UX Designer');
      expect(t.description, '');
      expect(t.requiredCapabilities, ['GITHUB|JIRA', 'FIGMA|CANVA']);
      expect(t.workflowType, 'CHAIN');
    });
  });
}
