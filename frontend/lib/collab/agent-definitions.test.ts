/********************************************************
 파일명 : agent-definitions.test.ts (lib/collab)
 설 명 : 백엔드의 전문가 기본판 문서(backend/api/src/main/resources/agents, 이슈 #533) 머리말과 화면 상수
 (agents.ts·agent-style.ts)가 같은지 본다. 이름·역할·색·넘겨줄 상대를 두 곳에 적으므로 한쪽만 고치면 여기서 깨진다.
 *********************************************************/

import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { agentStyle } from '@/components/collab/agent-style';
import { CALLABLE_AGENTS } from './agents';

const DOCUMENT_ROOT = path.resolve(
  import.meta.dirname,
  '../../../backend/api/src/main/resources/agents',
);

/** 머리말은 `이름: 값` 다섯 줄뿐이라 YAML 해석기를 들이지 않는다. 형식 검사는 서버가 한다. */
function header(file: string): Record<string, string> {
  const text = readFileSync(path.join(DOCUMENT_ROOT, file), 'utf-8');
  const lines = text.split('---')[1].trim().split(/\r?\n/);
  return Object.fromEntries(
    lines.map((line) => {
      const colon = line.indexOf(':');
      return [line.slice(0, colon).trim(), line.slice(colon + 1).trim()];
    }),
  );
}

const headers = readdirSync(DOCUMENT_ROOT)
  .filter((name) => name.endsWith('.md') && name !== 'README.md')
  .map(header);

describe('전문가 기본판 문서와 화면 상수', () => {
  it('전문가 목록이 같다', () => {
    const documented = headers.map(({ key }) => key).sort();
    const shown = CALLABLE_AGENTS.map(({ key }) => key)
      .filter((key) => key !== 'ai')
      .sort();
    expect(documented).toEqual(shown);
  });

  it.each(headers)('$key의 이름·역할·색·넘겨줄 상대가 같다', (document) => {
    const info = CALLABLE_AGENTS.find(({ key }) => key === document.key);
    expect(info).toMatchObject({
      label: document.label,
      role: document.description,
    });
    // `[law, sol]`처럼 적힌 목록. 버튼이 이 순서로 보이므로 순서까지 같아야 한다(이슈 #547).
    expect(document.handoff?.match(/\w+/g)).toEqual(info?.handoff);

    const style = agentStyle(document.key as Parameters<typeof agentStyle>[0]);
    expect(style.dot).toBe(`bg-${document.color}-500`);
    expect(style.bar).toBe(`border-l-${document.color}-500`);
    expect(style.badge).toContain(`bg-${document.color}-`);
  });
});
