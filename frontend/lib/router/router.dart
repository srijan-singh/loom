import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:loom_ui/services/storage_service.dart';
import 'package:loom_ui/ui/screens/app_shell.dart';
import 'package:loom_ui/ui/screens/dashboard/dashboard_screen.dart';
import 'package:loom_ui/ui/screens/library_screen.dart';
import 'package:loom_ui/ui/screens/onboarding/agent_detection_screen.dart';
import 'package:loom_ui/ui/screens/onboarding/agent_test_screen.dart';
import 'package:loom_ui/ui/screens/onboarding/welcome_screen.dart';
import 'package:loom_ui/ui/screens/sessions_screen.dart';
import 'package:loom_ui/ui/screens/settings_screen.dart';
import 'package:loom_ui/ui/screens/workspaces/knowledge_detail_screen.dart';
import 'package:loom_ui/ui/screens/workspaces/template_selection_screen.dart';
import 'package:loom_ui/ui/screens/workspaces/workspace_detail_screen.dart';
import 'package:loom_ui/ui/screens/workspaces_screen.dart';

/// All route constants in one place.
abstract class Routes {
  static const onboardingWelcome = '/onboarding/welcome';
  static const onboardingAgent = '/onboarding/agent';
  static const onboardingAgentTest = '/onboarding/agent/test';
  static const dashboard = '/dashboard';
  static const library = '/library';
  static const workspaces = '/workspaces';
  static const workspacesNew = '/workspaces/new';
  static const templates = '/templates';
  static const settings = '/settings';
  static const sessions = '/sessions';
}

// ---------------------------------------------------------------------------
// Providers
// ---------------------------------------------------------------------------

final storageServiceProvider = Provider<StorageService>((ref) {
  throw UnimplementedError('Override in ProviderScope');
});

final routerProvider = Provider<GoRouter>((ref) {
  final storage = ref.watch(storageServiceProvider);

  return GoRouter(
    initialLocation: Routes.dashboard,
    redirect: (context, state) {
      final onboarded = storage.isAgentSetupComplete();
      final inOnboarding = state.uri.path.startsWith('/onboarding');

      if (!onboarded && !inOnboarding) {
        return Routes.onboardingWelcome;
      }
      if (onboarded && inOnboarding) {
        return Routes.dashboard;
      }
      return null;
    },
    routes: [
      // ------------------------------------------------------------------
      // Onboarding (no shell)
      // ------------------------------------------------------------------
      GoRoute(
        path: Routes.onboardingWelcome,
        name: 'onboarding-welcome',
        builder: (_, _) => const OnboardingWelcomeScreen(),
      ),
      GoRoute(
        path: Routes.onboardingAgent,
        name: 'onboarding-agent',
        builder: (_, _) => const AgentDetectionScreen(),
      ),
      GoRoute(
        path: Routes.onboardingAgentTest,
        name: 'onboarding-agent-test',
        builder: (_, _) => const AgentTestScreen(),
      ),

      // ------------------------------------------------------------------
      // Main app shell
      // ------------------------------------------------------------------
      ShellRoute(
        builder: (_, state, child) => AppShell(child: child),
        routes: [
          GoRoute(
            path: Routes.dashboard,
            name: 'dashboard',
            builder: (_, _) => const DashboardScreen(),
          ),
          GoRoute(
            path: Routes.library,
            name: 'library',
            builder: (_, _) => const LibraryScreen(),
          ),
          GoRoute(
            path: Routes.workspaces,
            name: 'workspaces',
            builder: (_, _) => const WorkspacesScreen(),
          ),
          GoRoute(
            path: Routes.workspacesNew,
            name: 'workspaces-new',
            builder: (_, _) => const WorkspacesScreen(openNewDialog: true),
          ),
          GoRoute(
            path: '${Routes.workspaces}/:id',
            name: 'workspace-detail',
            builder: (_, state) => WorkspaceDetailScreen(
              workspaceId: state.pathParameters['id']!,
              initialTab: switch (state.uri.queryParameters['tab']) {
                'sessions' => 1,
                'knowledge' => 2,
                _ => 0,
              },
              initialWorkflowId: state.uri.queryParameters['workflowId'],
            ),
          ),
          GoRoute(
            path: '${Routes.workspaces}/:id/templates',
            name: 'workspace-templates',
            builder: (_, state) => TemplateSelectionScreen(
              workspaceId: state.pathParameters['id']!,
            ),
          ),
          GoRoute(
            path: '${Routes.workspaces}/:id/knowledge/:knowledgeId',
            name: 'knowledge-detail',
            builder: (_, state) => KnowledgeDetailScreen(
              workspaceId: state.pathParameters['id']!,
              knowledgeId: state.pathParameters['knowledgeId']!,
            ),
          ),
          GoRoute(
            path: Routes.templates,
            name: 'templates',
            builder: (_, _) => const LibraryScreen(),
          ),
          GoRoute(
            path: Routes.settings,
            name: 'settings',
            builder: (_, _) => const SettingsScreen(),
          ),
          GoRoute(
            path: Routes.sessions,
            name: 'sessions',
            builder: (_, _) => const SessionsScreen(),
          ),
          GoRoute(
            path: '${Routes.sessions}/:id',
            name: 'session-detail',
            builder: (_, _) => const DashboardScreen(),
          ),
        ],
      ),
    ],
  );
});
