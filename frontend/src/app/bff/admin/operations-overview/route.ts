import { NextRequest } from 'next/server';
import {
  buildBffJsonResponse,
  fetchBackendJson,
  forwardUpstreamFailure,
  resolveCorrelationId,
} from '@/lib/bffUpstream';
import type { AdminMessagingSummaryView, AdminOperationsOverviewBffResponse } from '@/lib/types/bff';
import type { JobQueueTelemetry, ResilienceOverview } from '@/lib/types/models';

interface RawMessagingStatus {
  brokerEnabled: boolean;
  brokerReachable: boolean | null;
  outboxPending: number;
  outboxPublished: number;
  outboxFailed: number;
  consumerProcessedCount: number;
  consumerFailureCount: number;
  dlqRoutedCount: number;
  queueDepths: Record<string, number> | null;
  dlqDepths: Record<string, number> | null;
}

function sumValues(map: Record<string, number> | null | undefined): number | null {
  if (!map) return null;
  return Object.values(map).reduce((acc, v) => acc + (typeof v === 'number' ? v : 0), 0);
}

export async function GET(request: NextRequest) {
  const correlationId = resolveCorrelationId(request);
  const auth = request.headers.get('authorization');
  if (!auth) {
    return buildBffJsonResponse(
      {
        timestamp: new Date().toISOString(),
        status: 401,
        code: 'UNAUTHORIZED',
        message: 'Yêu cầu đăng nhập quản trị',
        path: '/bff/admin/operations-overview',
        fields: null,
      },
      401,
      correlationId,
    );
  }

  const [msgRes, jobsRes, resilienceRes] = await Promise.all([
    fetchBackendJson<RawMessagingStatus>('/api/admin/messaging/status', {
      authorization: auth,
      correlationId,
    }),
    fetchBackendJson<JobQueueTelemetry>('/api/admin/jobs/queue-telemetry', {
      authorization: auth,
      correlationId,
    }),
    fetchBackendJson<ResilienceOverview>('/api/admin/integrations/resilience', {
      authorization: auth,
      correlationId,
    }),
  ]);

  // Immediate RBAC enforcement: never leak partial operations data to unauthorized callers
  for (const r of [msgRes, jobsRes, resilienceRes]) {
    if (!r.ok && (r.status === 401 || r.status === 403)) {
      return forwardUpstreamFailure(r, '/bff/admin/operations-overview', correlationId);
    }
  }

  // If every upstream failed, surface the primary failure status
  if (!msgRes.ok && !jobsRes.ok && !resilienceRes.ok) {
    return forwardUpstreamFailure(msgRes, '/bff/admin/operations-overview', correlationId);
  }

  const warnings: string[] = [];
  let degraded = false;
  let messaging: AdminMessagingSummaryView | null = null;
  let jobQueues: JobQueueTelemetry | null = null;
  let resilience: ResilienceOverview | null = null;

  if (msgRes.ok) {
    messaging = {
      brokerEnabled: msgRes.data.brokerEnabled,
      brokerReachable: msgRes.data.brokerReachable,
      outboxPending: msgRes.data.outboxPending,
      outboxPublished: msgRes.data.outboxPublished,
      outboxFailed: msgRes.data.outboxFailed,
      consumerProcessedCount: msgRes.data.consumerProcessedCount,
      consumerFailureCount: msgRes.data.consumerFailureCount,
      dlqRoutedCount: msgRes.data.dlqRoutedCount,
      totalQueueDepth: sumValues(msgRes.data.queueDepths),
      totalDlqDepth: sumValues(msgRes.data.dlqDepths),
    };
  } else {
    degraded = true;
    warnings.push('Không tải được trạng thái Outbox và RabbitMQ Event Backbone.');
  }

  if (jobsRes.ok) {
    jobQueues = jobsRes.data;
  } else {
    degraded = true;
    warnings.push('Không tải được số liệu hàng đợi Background Jobs.');
  }

  if (resilienceRes.ok) {
    resilience = resilienceRes.data;
  } else {
    degraded = true;
    warnings.push('Không tải được trạng thái Circuit Breaker & Bulkhead dịch vụ đối tác.');
  }

  const payload: AdminOperationsOverviewBffResponse = {
    messaging,
    jobQueues,
    resilience,
    degraded,
    warnings,
  };

  return buildBffJsonResponse(payload, 200, correlationId);
}
