import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/models/agent_capabilities.dart';
import 'package:loom_ui/models/workflow_template.dart';
import 'package:loom_ui/providers/canvas_providers.dart';
import 'package:loom_ui/providers/library_providers.dart';
import 'package:loom_ui/router/router.dart';
import 'package:loom_ui/services/api_client.dart';
import 'package:loom_ui/ui/components/confirm_dialog.dart';
import 'package:loom_ui/ui/components/empty_state.dart';
import 'package:loom_ui/ui/components/loom_button.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class TemplateSelectionScreen extends ConsumerStatefulWidget {
  final String workspaceId;

  /// Interval for polling `GET /agent/capabilities` while the screen is open.
  final Duration pollInterval;

  const TemplateSelectionScreen({
    required this.workspaceId,
    this.pollInterval = const Duration(seconds: 10),
    super.key,
  });

  @override
  ConsumerState<TemplateSelectionScreen> createState() =>
      _TemplateSelectionScreenState();
}

class _TemplateSelectionScreenState
    extends ConsumerState<TemplateSelectionScreen>
    with WidgetsBindingObserver {
  late Future<List<WorkflowTemplate>> _templatesFuture;
  AgentCapabilities? _capabilities;
  Object? _capabilitiesError;
  Timer? _pollTimer;
  String? _applyingTemplateId;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _templatesFuture = ref.read(apiClientProvider).getTemplates();
    _refreshCapabilities();
    _pollTimer = Timer.periodic(
      widget.pollInterval,
      (_) => _refreshCapabilities(),
    );
  }

  @override
  void dispose() {
    _pollTimer?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _refreshCapabilities();
    }
  }

  Future<void> _refreshCapabilities() async {
    try {
      final caps = await ref.read(apiClientProvider).getAgentCapabilities();
      if (!mounted) return;
      setState(() {
        _capabilities = caps;
        _capabilitiesError = null;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _capabilitiesError = e;
      });
    }
  }

  Future<void> _useTemplate(WorkflowTemplate template) async {
    if (_applyingTemplateId != null) return;
    final caps = _capabilities ?? const AgentCapabilities();
    final hasUnmet = template.requiredCapabilities.any(
      (req) => caps.checkRequirement(req) != RequirementStatus.met,
    );

    final message = hasUnmet
        ? 'Some steps will be left out. Continue?\n\n'
              'Missing or unconfirmed capabilities will be omitted. '
              'This adds a new workflow to this workspace.'
        : 'This adds a new workflow to this workspace.';

    final confirmed = await ConfirmDialog.show(
      context,
      title: 'Use ${template.name}?',
      message: message,
      confirmLabel: 'Use Template',
    );
    if (!confirmed || !mounted) return;

    final container = ProviderScope.containerOf(context, listen: false);
    final workspaceId = widget.workspaceId;
    setState(() => _applyingTemplateId = template.id);
    try {
      final workflow = await ref
          .read(apiClientProvider)
          .applyTemplate(
            template.id,
            workspaceId,
            capabilities: caps.capabilityNames,
          );
      container.invalidate(workspaceWorkflowsProvider(workspaceId));
      container.invalidate(agentsProvider);
      if (!mounted) return;
      final selected = ref
          .read(canvasNotifierProvider(workspaceId))
          .setWorkflow(workflow);
      if (!selected) {
        ScaffoldMessenger.maybeOf(context)?.showSnackBar(
          const SnackBar(
            content: Text(
              'Workflow saved but not selected: a run is in progress on '
              'this workspace.',
            ),
          ),
        );
        return;
      }
      context.go('${Routes.workspaces}/$workspaceId');
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.maybeOf(context)?.showSnackBar(
        SnackBar(content: Text('Could not apply template: $e')),
      );
    } finally {
      if (mounted) {
        setState(() => _applyingTemplateId = null);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    // Keep the workspace's CanvasNotifier alive across navigation back to Canvas.
    ref.watch(canvasNotifierProvider(widget.workspaceId));
    final colors = LoomColors.of(context);

    return Scaffold(
      backgroundColor: colors.bg,
      body: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          // App bar
          Container(
            height: 52,
            padding: const EdgeInsets.symmetric(horizontal: 16),
            decoration: BoxDecoration(
              color: colors.surface,
              border: Border(bottom: BorderSide(color: colors.line)),
            ),
            child: Row(
              children: [
                TextButton.icon(
                  onPressed: () =>
                      context.go('${Routes.workspaces}/${widget.workspaceId}'),
                  icon: const Icon(Icons.arrow_back_rounded, size: 16),
                  label: const Text('Canvas'),
                ),
                Container(
                  width: 1,
                  height: 20,
                  margin: const EdgeInsets.symmetric(horizontal: 12),
                  color: colors.line,
                ),
                Text(
                  'Choose a Template',
                  style: TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.w600,
                    color: colors.ink,
                  ),
                ),
              ],
            ),
          ),
          Expanded(
            child: Padding(
              padding: const EdgeInsets.fromLTRB(28, 20, 28, 28),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    "We'll build your workflow from what your agent has.",
                    style: TextStyle(fontSize: 14, color: colors.ink2),
                  ),
                  const SizedBox(height: 12),
                  _CapabilitiesStrip(
                    capabilities: _capabilities,
                    error: _capabilitiesError,
                  ),
                  const SizedBox(height: 20),
                  Expanded(
                    child: FutureBuilder<List<WorkflowTemplate>>(
                      future: _templatesFuture,
                      builder: (context, snapshot) {
                        if (snapshot.connectionState ==
                            ConnectionState.waiting) {
                          return const Center(
                            child: CircularProgressIndicator(),
                          );
                        }
                        if (snapshot.hasError) {
                          return EmptyState(
                            icon: Icons.error_outline_rounded,
                            headline: 'Could not load templates',
                            body: '${snapshot.error}',
                            actionLabel: 'Retry',
                            onAction: () => setState(() {
                              _templatesFuture = ref
                                  .read(apiClientProvider)
                                  .getTemplates();
                            }),
                          );
                        }
                        final templates = snapshot.data ?? const [];
                        if (templates.isEmpty) {
                          return const EmptyState(
                            icon: Icons.view_quilt_outlined,
                            headline: 'No templates available',
                            body: 'No workflow templates were found.',
                          );
                        }
                        final caps =
                            _capabilities ?? const AgentCapabilities();
                        return ListView.separated(
                          itemCount: templates.length,
                          separatorBuilder: (_, _) =>
                              const SizedBox(height: 12),
                          itemBuilder: (context, index) {
                            final template = templates[index];
                            return _TemplateCard(
                              template: template,
                              capabilities: caps,
                              applying: _applyingTemplateId == template.id,
                              disabled: _applyingTemplateId != null,
                              onUse: () => _useTemplate(template),
                            );
                          },
                        );
                      },
                    ),
                  ),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _CapabilitiesStrip extends StatelessWidget {
  final AgentCapabilities? capabilities;
  final Object? error;

  const _CapabilitiesStrip({required this.capabilities, required this.error});

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final caps = capabilities;

    String summary;
    if (error != null) {
      summary = 'Could not read agent capabilities';
    } else if (caps == null) {
      summary = 'Checking agent capabilities...';
    } else if (caps.isUnknown) {
      summary = 'Agent (${caps.agent}): capabilities unknown';
    } else {
      final names = caps.capabilityNames;
      summary = names.isEmpty
          ? 'Agent (${caps.agent}): no MCP servers or commands detected'
          : 'Agent (${caps.agent}): ${names.join(', ')}';
    }

    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
      decoration: BoxDecoration(
        color: colors.sunken,
        borderRadius: BorderRadius.circular(LoomRadius.control),
        border: Border.all(color: colors.line),
      ),
      child: Row(
        children: [
          Icon(Icons.bolt_rounded, size: 15, color: colors.ink3),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              summary,
              style: TextStyle(fontSize: 12.5, color: colors.ink2),
              overflow: TextOverflow.ellipsis,
            ),
          ),
        ],
      ),
    );
  }
}

class _TemplateCard extends StatelessWidget {
  final WorkflowTemplate template;
  final AgentCapabilities capabilities;
  final bool applying;
  final bool disabled;
  final VoidCallback onUse;

  const _TemplateCard({
    required this.template,
    required this.capabilities,
    required this.applying,
    required this.disabled,
    required this.onUse,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final reqs = template.requiredCapabilities;
    final worksBestWith = reqs
        .map((r) => r.split('|').map((s) => s.trim()).join(' or '))
        .join(' + ');

    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: colors.surface,
        borderRadius: BorderRadius.circular(LoomRadius.card),
        border: Border.all(color: colors.line),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Container(
            width: 36,
            height: 36,
            decoration: BoxDecoration(
              color: colors.accentTint,
              borderRadius: BorderRadius.circular(LoomRadius.control),
            ),
            child: Icon(_iconFor(template.icon), size: 18, color: colors.accent),
          ),
          const SizedBox(width: 14),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  template.name,
                  style: TextStyle(
                    fontSize: 15,
                    fontWeight: FontWeight.w600,
                    color: colors.ink,
                  ),
                ),
                if (template.description.isNotEmpty) ...[
                  const SizedBox(height: 4),
                  Text(
                    template.description,
                    style: TextStyle(fontSize: 13, color: colors.ink2),
                  ),
                ],
                if (reqs.isNotEmpty) ...[
                  const SizedBox(height: 10),
                  Text(
                    'Works best with: $worksBestWith',
                    style: TextStyle(fontSize: 12, color: colors.ink3),
                  ),
                  const SizedBox(height: 6),
                  Wrap(
                    spacing: 6,
                    runSpacing: 6,
                    children: [
                      for (final req in reqs)
                        _CompatibilityChip(
                          requirement: req,
                          status: capabilities.checkRequirement(req),
                        ),
                    ],
                  ),
                ],
              ],
            ),
          ),
          const SizedBox(width: 16),
          LoomButton(
            label: 'Use Template',
            loading: applying,
            onPressed: disabled ? null : onUse,
          ),
        ],
      ),
    );
  }

  static IconData _iconFor(String icon) => switch (icon) {
    'code' => Icons.code_rounded,
    'palette' => Icons.palette_outlined,
    _ => Icons.account_tree_rounded,
  };
}

class _CompatibilityChip extends StatelessWidget {
  final String requirement;
  final RequirementStatus status;

  const _CompatibilityChip({
    required this.requirement,
    required this.status,
  });

  @override
  Widget build(BuildContext context) {
    final colors = LoomColors.of(context);
    final label = requirement.split('|').map((s) => s.trim()).join(' | ');

    final (bg, fg, text) = switch (status) {
      RequirementStatus.met => (colors.successTint, colors.success, '✓ $label'),
      RequirementStatus.missing => (
        colors.dangerTint,
        colors.danger,
        '✗ $label · missing',
      ),
      RequirementStatus.unknown => (
        colors.sunken,
        colors.ink3,
        '$label · unknown',
      ),
    };

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: bg,
        borderRadius: BorderRadius.circular(LoomRadius.control),
      ),
      child: Text(
        text,
        style: TextStyle(
          fontSize: 11.5,
          fontWeight: FontWeight.w500,
          color: fg,
        ),
      ),
    );
  }
}
