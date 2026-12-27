import 'dart:math' as math;
import 'package:flutter/material.dart';
import 'package:loom_ui/models/workflow_definition.dart';
import 'package:loom_ui/ui/theme/loom_theme.dart';

class WorkflowGraphPainter extends CustomPainter {
  final List<WorkflowNode> nodes;
  final List<WorkflowEdge> edges;
  final Map<String, AgentExecutionStatus> nodeStatuses;
  final LoomColors colors;
  final double animationProgress;

  static const nodeWidth = 180.0;
  static const nodeHeight = 72.0;

  const WorkflowGraphPainter({
    required this.nodes,
    required this.edges,
    required this.nodeStatuses,
    required this.colors,
    required this.animationProgress,
  });

  /// Node positions are grid units for every workflow: column and row, in
  /// steps of 240 and 140 pixels from the canvas margin.
  static double getPixelX(double px) => 60 + px * 240;
  static double getPixelY(double py) => 80 + py * 140;

  @override
  void paint(Canvas canvas, Size size) {
    final nodeMap = {for (final n in nodes) n.id: n};

    for (final edge in edges) {
      final from = nodeMap[edge.fromNodeId];
      final to = nodeMap[edge.toNodeId];
      if (from == null || to == null) continue;

      final fromStatus = nodeStatuses[from.id] ?? AgentExecutionStatus.waiting;
      final toStatus = nodeStatuses[to.id] ?? AgentExecutionStatus.waiting;

      final isCompleted = fromStatus == AgentExecutionStatus.completed &&
          (toStatus == AgentExecutionStatus.completed ||
              toStatus == AgentExecutionStatus.failed);
      final isActive = fromStatus == AgentExecutionStatus.completed &&
          toStatus == AgentExecutionStatus.running;

      final x1 = getPixelX(from.positionX);
      final y1 = getPixelY(from.positionY);
      final x2 = getPixelX(to.positionX);
      final y2 = getPixelY(to.positionY);

      Offset start;
      Offset end;

      if (x2 > x1 + nodeWidth / 2) {
        start = Offset(x1 + nodeWidth, y1 + nodeHeight / 2);
        end = Offset(x2, y2 + nodeHeight / 2);
      } else if (y2 > y1 + nodeHeight / 2) {
        start = Offset(x1 + nodeWidth / 2, y1 + nodeHeight);
        end = Offset(x2 + nodeWidth / 2, y2);
      } else {
        start = Offset(x1 + nodeWidth / 2, y1);
        end = Offset(x2 + nodeWidth / 2, y2 + nodeHeight);
      }

      final path = Path()..moveTo(start.dx, start.dy);
      final dx = (end.dx - start.dx).abs() * 0.5;
      path.cubicTo(
        start.dx + dx,
        start.dy,
        end.dx - dx,
        end.dy,
        end.dx,
        end.dy,
      );

      if (isActive) {
        final linePaint = Paint()
          ..color = colors.accent
          ..strokeWidth = 2.5
          ..style = PaintingStyle.stroke;
        canvas.drawPath(path, linePaint);

        // Travelling dot
        for (final metric in path.computeMetrics()) {
          final tangent =
              metric.getTangentForOffset(metric.length * animationProgress);
          if (tangent != null) {
            final dotPaint = Paint()..color = colors.accent;
            canvas.drawCircle(tangent.position, 5.0, dotPaint);

            final dotInner = Paint()..color = Colors.white;
            canvas.drawCircle(tangent.position, 2.5, dotInner);
          }
        }

        _drawArrow(canvas, end, _pathAngleAtEnd(path), linePaint);
      } else if (isCompleted) {
        final linePaint = Paint()
          ..color = colors.success
          ..strokeWidth = 2.0
          ..style = PaintingStyle.stroke;
        canvas.drawPath(path, linePaint);
        _drawArrow(canvas, end, _pathAngleAtEnd(path), linePaint);
      } else {
        // Inactive: grey dashed line
        final dashPaint = Paint()
          ..color = colors.lineStrong
          ..strokeWidth = 1.5
          ..style = PaintingStyle.stroke;
        _drawDashedPath(canvas, path, dashPaint);
        _drawArrow(canvas, end, _pathAngleAtEnd(path), dashPaint);
      }
    }
  }

  void _drawDashedPath(
    Canvas canvas,
    Path path,
    Paint paint, {
    double dashWidth = 6,
    double dashSpace = 4,
  }) {
    for (final metric in path.computeMetrics()) {
      var distance = 0.0;
      while (distance < metric.length) {
        final end = math.min(distance + dashWidth, metric.length);
        canvas.drawPath(metric.extractPath(distance, end), paint);
        distance += dashWidth + dashSpace;
      }
    }
  }

  double _pathAngleAtEnd(Path path) {
    for (final metric in path.computeMetrics()) {
      final tangent = metric.getTangentForOffset(metric.length);
      if (tangent != null) {
        return math.atan2(tangent.vector.dy, tangent.vector.dx);
      }
    }
    return 0.0;
  }

  void _drawArrow(Canvas canvas, Offset position, double angle, Paint paint) {
    const arrowSize = 8.0;
    final p1 = position -
        Offset(
          math.cos(angle - 0.45) * arrowSize,
          math.sin(angle - 0.45) * arrowSize,
        );
    final p2 = position -
        Offset(
          math.cos(angle + 0.45) * arrowSize,
          math.sin(angle + 0.45) * arrowSize,
        );
    final arrowPath = Path()
      ..moveTo(position.dx, position.dy)
      ..lineTo(p1.dx, p1.dy)
      ..lineTo(p2.dx, p2.dy)
      ..close();
    final fillPaint = Paint()
      ..color = paint.color
      ..style = PaintingStyle.fill;
    canvas.drawPath(arrowPath, fillPaint);
  }

  @override
  bool shouldRepaint(covariant WorkflowGraphPainter oldDelegate) =>
      oldDelegate.animationProgress != animationProgress ||
      oldDelegate.nodeStatuses != nodeStatuses ||
      oldDelegate.nodes != nodes ||
      oldDelegate.edges != edges ||
      oldDelegate.colors != colors;
}
