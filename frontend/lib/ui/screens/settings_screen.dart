import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:loom_ui/providers/agent_providers.dart';
import 'package:loom_ui/providers/workspace_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/agent_detector.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/confirm_dialog.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/skeleton_loader.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class SettingsScreen extends ConsumerWidget {
  const SettingsScreen({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final colors = LoomColors.of(context);
    final config = ref.watch(storageServiceProvider).loadAgentConfig();
    final statusAsync = ref.watch(agentStatusProvider);

    final label = config == null
        ? null
        : knownAgents
            .where((a) => a.id == config.type)
            .map((a) => a.label)
            .firstOrNull;

    return Scaffold(
      backgroundColor: colors.bg,
      body: SingleChildScrollView(
        padding: const EdgeInsets.all(28),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Coding agent',
              style: TextStyle(
                fontSize: 18,
                fontWeight: FontWeight.w600,
                color: colors.ink,
              ),
            ),
            const SizedBox(height: 4),
            Text(
              'The agent Loom drives to run your workflow nodes.',
              style: TextStyle(fontSize: 13, color: colors.ink2),
            ),
            const SizedBox(height: 20),
            if (config == null)
              EmptyState(
                key: const ValueKey('settings-empty-state'),
                icon: Icons.cable_rounded,
                headline: 'No coding agent configured',
                body: 'Run onboarding to choose the agent Loom should drive.',
                colors: colors,
              )
            else
              Container(
                key: const ValueKey('settings-agent-card'),
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
                decoration: BoxDecoration(
                  color: colors.surface,
                  borderRadius: BorderRadius.circular(LoomRadius.card),
                  border: Border.all(color: colors.line),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      label ?? 'Custom agent',
                      style: TextStyle(
                        fontSize: 14,
                        fontWeight: FontWeight.w600,
                        color: colors.ink,
                      ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      config.path,
                      style: TextStyle(fontSize: 12, color: colors.ink3),
                    ),
                    const SizedBox(height: 8),
                    statusAsync.when(
                      skipLoadingOnReload: true,
                      loading: () =>
                          const SkeletonListLoader(itemCount: 1, height: 18),
                      error: (e, _) => Text(
                        'Status unavailable: $e',
                        key: const ValueKey('settings-agent-status'),
                        style: TextStyle(fontSize: 12.5, color: colors.danger),
                      ),
                      data: (status) => Text(
                        _statusText(status),
                        key: const ValueKey('settings-agent-status'),
                        style: TextStyle(
                          fontSize: 12.5,
                          color: status?.state == AgentConnectionState.failed
                              ? colors.danger
                              : colors.ink2,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            const SizedBox(height: 32),
            Text(
              'Session history',
              style: TextStyle(
                fontSize: 18,
                fontWeight: FontWeight.w600,
                color: colors.ink,
              ),
            ),
            const SizedBox(height: 4),
            Text(
              'Delete sessions, with their agent output, after this long.',
              style: TextStyle(fontSize: 13, color: colors.ink2),
            ),
            const SizedBox(height: 12),
            const _RetentionSetting(),
          ],
        ),
      ),
    );
  }

  static String _statusText(AgentStatus? status) {
    if (status == null) return 'Engine started without a coding agent.';
    return switch (status.state) {
      AgentConnectionState.connected =>
        'Connected${status.version != null ? ' · ${status.version}' : ''}',
      AgentConnectionState.failed =>
        'Connection failed${status.error != null ? ': ${status.error}' : ''}',
      AgentConnectionState.connecting => 'Connecting…',
    };
  }
}

/// Choice of how long to keep sessions; applied when saved and at each start.
class _RetentionSetting extends ConsumerStatefulWidget {
  const _RetentionSetting();

  @override
  ConsumerState<_RetentionSetting> createState() => _RetentionSettingState();
}

class _RetentionSettingState extends ConsumerState<_RetentionSetting> {
  static const _options = {
    null: 'Keep forever',
    7: 'After 1 week',
    14: 'After 2 weeks',
    30: 'After 1 month',
  };

  late int? _days = ref.read(storageServiceProvider).loadSessionRetentionDays();

  Future<void> _change(int? days) async {
    final previous = _days;
    if (days != null) {
      final ok = await ConfirmDialog.show(
        context,
        title: 'Delete sessions older than $days days?',
        message:
            'Older sessions and their output are deleted now, and again each time Loom starts. This cannot be undone.',
        confirmLabel: 'Delete',
        isDestructive: true,
      );
      if (!ok || !mounted) return;
    }
    final storage = ref.read(storageServiceProvider);
    final messenger = ScaffoldMessenger.of(context);
    var saved = false;
    try {
      saved = await storage.saveSessionRetentionDays(days);
    } catch (_) {
      saved = false;
    }
    if (!saved) {
      if (mounted) {
        setState(() => _days = previous);
        messenger.showSnackBar(
          const SnackBar(
            content: Text('Could not save the retention setting.'),
          ),
        );
      }
      return;
    }
    if (!mounted) return;
    setState(() => _days = days);
    final outcome = await pruneOldSessions(
      ProviderScope.containerOf(context, listen: false),
    );
    if (!mounted) return;
    if (outcome.failed) {
      messenger.showSnackBar(
        const SnackBar(
          content: Text(
            'Retention policy saved, but the immediate prune did not complete.',
          ),
        ),
      );
    } else if (outcome.summary != null) {
      messenger.showSnackBar(SnackBar(content: Text(outcome.summary!)));
    }
  }

  @override
  Widget build(BuildContext context) {
    return DropdownButton<int?>(
      key: const ValueKey('settings-retention'),
      value: _days,
      items: [
        for (final e in _options.entries)
          DropdownMenuItem(value: e.key, child: Text(e.value)),
      ],
      onChanged: _change,
    );
  }
}
