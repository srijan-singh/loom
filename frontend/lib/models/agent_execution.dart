enum AgentExecutionStatus { pending, running, completed, failed }

AgentExecutionStatus _statusFromString(String? s) {
  switch (s?.toUpperCase()) {
    case 'RUNNING':
      return AgentExecutionStatus.running;
    case 'COMPLETED':
      return AgentExecutionStatus.completed;
    case 'FAILED':
    case 'TIMED_OUT':
      return AgentExecutionStatus.failed;
    default: // PENDING, QUEUED
      return AgentExecutionStatus.pending;
  }
}

class AgentExecution {
  final String id;
  final String sessionId;
  final String agentDefinitionId;
  final AgentExecutionStatus status;
  final String? output;
  final String? report;
  final int startedAt;
  final int? completedAt;

  const AgentExecution({
    required this.id,
    required this.sessionId,
    required this.agentDefinitionId,
    required this.status,
    this.output,
    this.report,
    required this.startedAt,
    this.completedAt,
  });

  factory AgentExecution.fromJson(Map<String, dynamic> json) => AgentExecution(
    id: json['id'] as String,
    sessionId: json['sessionId'] as String,
    agentDefinitionId: json['agentDefinitionId'] as String? ?? '',
    status: _statusFromString(json['status'] as String?),
    output: json['output'] as String?,
    report: json['report'] as String?,
    startedAt: (json['startedAt'] as num).toInt(),
    completedAt: (json['completedAt'] as num?)?.toInt(),
  );
}
