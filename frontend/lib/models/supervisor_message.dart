/// One entry of a supervisor session's log: who said what to whom.
/// [kind] is `decision`, `answer`, `note`, `review`, `approved` or `override`.
class SupervisorMessage {
  final String id;
  final String sender;
  final String recipient;
  final String kind;
  final String text;
  final int createdAt;

  const SupervisorMessage({
    required this.id,
    required this.sender,
    required this.recipient,
    required this.kind,
    required this.text,
    required this.createdAt,
  });

  factory SupervisorMessage.fromJson(Map<String, dynamic> json) =>
      SupervisorMessage(
        id: json['id'] as String? ?? '',
        sender: json['sender'] as String? ?? '',
        recipient: json['recipient'] as String? ?? '',
        kind: json['kind'] as String? ?? '',
        text: json['text'] as String? ?? '',
        createdAt: (json['createdAt'] as num?)?.toInt() ?? 0,
      );
}
