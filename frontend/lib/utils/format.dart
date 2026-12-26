import 'package:intl/intl.dart';

/// "just now", "5m ago", "3h ago", "2d ago", then "Mar 4" ("Mar 4, 2025" in other years).
String relativeTime(int epochMs) {
  final at = DateTime.fromMillisecondsSinceEpoch(epochMs);
  final diff = DateTime.now().difference(at);
  if (diff.inSeconds < 60) return 'just now';
  if (diff.inMinutes < 60) return '${diff.inMinutes}m ago';
  if (diff.inHours < 24) return '${diff.inHours}h ago';
  if (diff.inDays < 7) return '${diff.inDays}d ago';
  return DateFormat(at.year == DateTime.now().year ? 'MMM d' : 'MMM d, y')
      .format(at);
}

/// "<1s", "42s", "3m 05s", "1h 02m".
String formatDuration(int ms) {
  final s = ms ~/ 1000;
  if (s < 1) return '<1s';
  if (s < 60) return '${s}s';
  final m = s ~/ 60;
  if (m < 60) return '${m}m ${(s % 60).toString().padLeft(2, '0')}s';
  return '${m ~/ 60}h ${(m % 60).toString().padLeft(2, '0')}m';
}

/// "Mar 4, 2026 14:05:09".
String formatTimestamp(int epochMs) =>
    DateFormat('MMM d, y HH:mm:ss')
        .format(DateTime.fromMillisecondsSinceEpoch(epochMs));
