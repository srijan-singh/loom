import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/models/supervisor_message.dart';
import 'package:loom_ui/providers/canvas_providers.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

/// What the user may answer a held decision with: who to hand work to, what
/// to tell them, or that the goal is met.
typedef DecisionOverride = ({
  bool done,
  List<String> dispatchTo,
  String message,
});

/// The supervisor's conversation with its workers and the user. The user can
/// add a note, and approve or override a decision the supervisor holds.
class SupervisorLogPanel extends ConsumerStatefulWidget {
  final String sessionId;

  /// Workers by node id, for names and for choosing whom to dispatch to.
  final Map<String, String> workers;

  /// Node id to name, for the supervisor and the workers.
  final Map<String, String> names;

  /// Whether the session is running: only then can a decision be answered.
  final bool running;

  const SupervisorLogPanel({
    required this.sessionId,
    required this.workers,
    required this.names,
    required this.running,
    super.key,
  });

  @override
  ConsumerState<SupervisorLogPanel> createState() => _SupervisorLogPanelState();
}

class _SupervisorLogPanelState extends ConsumerState<SupervisorLogPanel> {
  final _note = TextEditingController();

  @override
  void dispose() {
    _note.dispose();
    super.dispose();
  }

  String _who(String id) => id == 'user' ? 'You' : widget.names[id] ?? id;

  /// Whether the server took it.
  Future<bool> _send(String path, Object? data) async {
    try {
      await ref.read(apiClientProvider).post(path, data: data);
      return true;
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.maybeOf(context)
            ?.showSnackBar(SnackBar(content: Text('Could not send it: $e')));
      }
      return false;
    }
  }

  Future<void> _sendNote() async {
    final text = _note.text.trim();
    if (text.isEmpty) return;
    final sent = await _send('/sessions/${widget.sessionId}/messages', {
      'text': text,
    });
    // A failed note stays to be sent again, and so does a newer one.
    if (sent && mounted && _note.text.trim() == text) _note.clear();
  }

  /// The decision is bound to the review the user saw, not to whichever is
  /// held when the request arrives.
  Future<void> _approve(String reviewId) => _send(
    '/sessions/${widget.sessionId}/decision/approve',
    {'reviewId': reviewId},
  );

  Future<void> _override(String reviewId) async {
    final choice = await showDialog<DecisionOverride>(
      context: context,
      builder: (_) => _OverrideDialog(workers: widget.workers),
    );
    if (choice == null) return;
    await _send('/sessions/${widget.sessionId}/decision/override', {
      'reviewId': reviewId,
      'done': choice.done,
      'dispatchTo': choice.dispatchTo,
      'message': choice.message,
    });
  }

  /// The last review nothing has answered since, whatever the user has said
  /// in the meantime.
  SupervisorMessage? _unanswered(List<SupervisorMessage> messages) {
    for (final m in messages.reversed) {
      if (m.kind == 'review') return m;
      if (m.kind == 'approved' || m.kind == 'override' || m.kind == 'decision') {
        return null;
      }
    }
    return null;
  }

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final messages =
        ref.watch(supervisorMessagesProvider(widget.sessionId)).value ??
        const <SupervisorMessage>[];
    // After the run ends an unanswered review stays in the log as history.
    final held = widget.running ? _unanswered(messages) : null;

    return Container(
      constraints: const BoxConstraints(maxHeight: 240),
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 8),
      decoration: BoxDecoration(
        color: colors.surface,
        border: Border(top: BorderSide(color: colors.lineStrong)),
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'Supervisor log',
            style: TextStyle(
              fontSize: 12,
              fontWeight: FontWeight.w600,
              color: colors.ink,
            ),
          ),
          const SizedBox(height: 4),
          Flexible(
            child: ListView(
              shrinkWrap: true,
              reverse: true,
              children: [
                for (final m in messages.reversed)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 2),
                    child: Text(
                      '${_who(m.sender)} → ${_who(m.recipient)} '
                      '(${m.kind}): ${m.text}',
                      style: TextStyle(fontSize: 12, color: colors.ink),
                    ),
                  ),
              ],
            ),
          ),
          if (held != null)
            Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Row(
                children: [
                  Text(
                    'The supervisor waits for your decision.',
                    style: TextStyle(fontSize: 12, color: colors.ink),
                  ),
                  const Spacer(),
                  LoomButton(
                    label: 'Override',
                    compact: true,
                    variant: LoomButtonVariant.secondary,
                    onPressed: () => _override(held.id),
                  ),
                  const SizedBox(width: 8),
                  LoomButton(
                    label: 'Approve',
                    compact: true,
                    onPressed: () => _approve(held.id),
                  ),
                ],
              ),
            ),
          TextField(
            controller: _note,
            style: const TextStyle(fontSize: 12),
            decoration: const InputDecoration(
              isDense: true,
              hintText: 'Tell the supervisor something',
            ),
            onSubmitted: (_) => _sendNote(),
          ),
        ],
      ),
    );
  }
}

class _OverrideDialog extends StatefulWidget {
  final Map<String, String> workers;

  const _OverrideDialog({required this.workers});

  @override
  State<_OverrideDialog> createState() => _OverrideDialogState();
}

class _OverrideDialogState extends State<_OverrideDialog> {
  final _message = TextEditingController();
  final _chosen = <String>{};
  bool _done = false;

  @override
  void dispose() {
    _message.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    title: const Text('Override the decision'),
    content: SizedBox(
      width: 360,
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          CheckboxListTile(
            contentPadding: EdgeInsets.zero,
            controlAffinity: ListTileControlAffinity.leading,
            title: const Text('The goal is met: finish'),
            value: _done,
            onChanged: (v) => setState(() => _done = v ?? false),
          ),
          if (!_done)
            for (final w in widget.workers.entries)
              CheckboxListTile(
                contentPadding: EdgeInsets.zero,
                controlAffinity: ListTileControlAffinity.leading,
                title: Text('Dispatch to ${w.value}'),
                value: _chosen.contains(w.key),
                onChanged: (v) => setState(
                  () => v == true ? _chosen.add(w.key) : _chosen.remove(w.key),
                ),
              ),
          TextField(
            controller: _message,
            minLines: 2,
            maxLines: 4,
            decoration: const InputDecoration(labelText: 'Message'),
          ),
        ],
      ),
    ),
    actions: [
      LoomButton(
        label: 'Cancel',
        variant: LoomButtonVariant.secondary,
        compact: true,
        onPressed: () => Navigator.of(context).pop(),
      ),
      LoomButton(
        label: 'Override',
        compact: true,
        onPressed: _done || _chosen.isNotEmpty
            ? () => Navigator.of(context).pop((
                done: _done,
                dispatchTo: _done ? <String>[] : _chosen.toList(),
                message: _message.text.trim(),
              ))
            : null,
      ),
    ],
  );
}
