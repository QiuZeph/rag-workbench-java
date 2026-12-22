import { describe, expect, it } from 'vitest';
import { parseSseFrame } from '@/lib/api-client';
import { AGENTIC_STAGE_LABEL, QUALITY_STATUS_META, REVIEW_MODE_META } from '@/lib/format';

describe('frontend Agentic RAG & review workbench contracts', () => {
  it('parses stage SSE event cleanly alongside legacy events', () => {
    const stageFrame = [
      'event: stage',
      'data: {"type":"stage","stage":"plan","round":1,"message":"已规划 2 个子问题","detail":{"subQuestions":2}}',
    ].join('\n');
    const parsed = parseSseFrame(stageFrame);
    expect(parsed).not.toBeNull();
    expect(parsed?.type).toBe('stage');
    if (parsed?.type === 'stage') {
      expect(parsed.stage).toBe('plan');
      expect(parsed.round).toBe(1);
      expect(parsed.message).toBe('已规划 2 个子问题');
    }

    const tokenFrame = 'event: token\ndata: {"type":"token","text":"hello"}';
    const token = parseSseFrame(tokenFrame);
    expect(token?.type).toBe('token');

    const unknownFrame = 'event: future_ext\ndata: {"type":"future_ext","x":1}';
    expect(parseSseFrame(unknownFrame)).toBeNull();
  });

  it('exposes labels for all review modes, quality statuses, and agentic stages', () => {
    expect(Object.keys(REVIEW_MODE_META).sort()).toEqual(['auto', 'manual', 'on_risk']);
    expect(Object.keys(QUALITY_STATUS_META).sort()).toEqual([
      'error',
      'passed',
      'review_required',
      'warning',
    ]);
    expect(AGENTIC_STAGE_LABEL.plan).toBeTruthy();
    expect(AGENTIC_STAGE_LABEL.sca).toBeTruthy();
    expect(AGENTIC_STAGE_LABEL.rewrite).toBeTruthy();
    expect(AGENTIC_STAGE_LABEL.degraded).toBeTruthy();
  });
});
