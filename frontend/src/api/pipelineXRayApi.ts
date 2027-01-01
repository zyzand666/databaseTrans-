import { http, unwrap } from './client';
import type { PipelineProbeRequest, PipelineProbeResult } from '../types/pipelineXRay';

export const PIPELINE_PROBE_TIMEOUT_MS = 60000;

export function runPipelineProbe(
  jobId: string,
  req?: PipelineProbeRequest
): Promise<PipelineProbeResult> {
  return unwrap<PipelineProbeResult>(
    http.post(`/jobs/${encodeURIComponent(jobId)}/pipeline-probe`, req ?? {}, {
      timeout: PIPELINE_PROBE_TIMEOUT_MS,
    })
  );
}

export const pipelineXRayApi = {
  runPipelineProbe,
};
