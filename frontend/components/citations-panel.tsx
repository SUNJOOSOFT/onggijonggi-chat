'use client';

/********************************************************
 파일명 : citations-panel.tsx
 설 명 : 근거 인용 패널. 호출부가 지정한 메시지 아래 근거 문서 목록을 접이식으로 보여준다. 개인
 채팅의 병렬 조회 loading과 협업방 `chat.answer`의 즉시 success 상태를 함께 표현한다.
 restrictedResultsOmitted는 건수·제목 없이 제네릭 문구만 덧붙인다(판정은 서버 몫).
 score는 숫자 그대로 보여주고 색으로 등급화하지 않는다 — 등급 판정은 CLIENT 몫이 아니다.
 방 문서 근거에는 문서의 보안 등급(이슈 #544)이 대외비 이상이거나 판정 전일 때만 칩을 붙인다.
 loc은 "N쪽"·"N번째 문단"으로 바꿔 보여주고, 과거 메시지처럼 없거나 모양이 다르면 생략한다(이슈 #352).
 같은 문서에서 청크 여러 개가 근거로 쓰이면 docId가 같아지므로, 목록 key는 chunkId를 우선
 쓰고 없으면(과거 메시지) 배열 index로 보강한다.
 groundingNotice는 citations가 비어 있어도 단독으로 패널을 띄운다(이슈 #353) — "근거를 못
 찾았다"와 "검색을 못 했다"를 서로 다른 문구로 구분해, 답변이 문서 기반이 아님을 알린다.
 무엇으로 답했는지는 말하지 않는다 — 이 경우 웹 검색으로 답할 수도 있어서다(이슈 #368).
 웹 출처(kind WEB, 이슈 #401)는 방 문서 근거와 섞지 않고 "🌐 웹 출처" 버튼을 따로 둔다 — 문서에서
 근거를 못 찾고 웹으로 답했을 때 "근거 N건"과 "근거를 찾지 못했다"가 함께 보이지 않게 한다. 웹 항목은
 http·https 주소만 새 탭 링크로 열고, 점수는 없어 보이지 않는다. 모르는 종류의 근거는 보이지 않는다.
 방 대화 출처(kind CONVERSATION, 이슈 #531)도 "💬 방 대화" 버튼을 따로 두고, 항목을 누르면 그 메시지로 이동한다.
 서류철 근거(kind KNOWLEDGE, 이슈 #537)는 "📁 서류철" 버튼을 따로 두고, 항목에 답할 때의 노드 · 이름 · 버전과 발췌를 보인다.
 저장된 기억(kind MEMORY, 이슈 #541)은 하나마다 따로 접고 펴는 줄이다(memory-citations.tsx).
 *********************************************************/

import { AnimatePresence, motion } from 'framer-motion';
import { Folder } from 'lucide-react';
import { type ReactNode, useId, useState } from 'react';

import type { Citation } from '@/lib/api/chat';
import {
  CONVERSATION_CITATION,
  DOCUMENT_CITATION,
  KNOWLEDGE_CITATION,
  MEMORY_CITATION,
  WEB_CITATION,
  citationKey,
  citationKind,
  hostOf,
  plainSnippet,
  safeWebUrl,
} from '@/lib/chat/citations';
import { readableUrl, withoutDisguising } from '@/lib/chat/visible-text';
import type { ChatAnswerFrame } from '@/lib/transport/frames';
import { CitationGrade } from './grade-chip';
import {
  ChevronDownIcon,
  EyeIcon,
  FileIcon,
  GlobeIcon,
  InfoIcon,
  LoaderIcon,
  LockIcon,
  MessageIcon,
} from './icons';
import { MemoryCitations } from './memory-citations';

/** groundingNotice 값을 사람이 읽는 안내 문구로 바꾼다. */
function groundingNoticeText(
  notice: ChatAnswerFrame['groundingNotice'],
): string | null {
  if (notice === 'no_evidence') return '문서에서 근거를 찾지 못했습니다.';
  if (notice === 'unavailable') return '문서 검색을 하지 못했습니다.';
  return null;
}

/** loc("page=N"·"para=N")을 사람이 읽는 위치 문구로 바꾼다(이슈 #352). 모양이 다르거나
 * 없으면(과거 메시지) null — 호출부가 위치 표시 자체를 건너뛴다. */
function formatLoc(loc: string | null | undefined): string | null {
  if (!loc) return null;
  const page = loc.match(/^page=(\d+)$/);
  if (page) return `${page[1]}쪽`;
  const para = loc.match(/^para=(\d+)$/);
  if (para) return `${para[1]}번째 문단`;
  return null;
}

/** 웹 출처를 찾은 검색어들(중복 없이, 처음 나온 순서). 검색 없이 읽은 주소는 검색어가 없다. */
function webQueries(web: Citation[]): string[] {
  const queries: string[] = [];
  for (const citation of web) {
    const query = citation.query && withoutDisguising(citation.query);
    if (query && !queries.includes(query)) {
      queries.push(query);
    }
  }
  return queries;
}

export interface CitationsState {
  status: 'loading' | 'error' | 'success';
  citations?: Citation[];
  restrictedResultsOmitted?: boolean;
  /** 방 문서 검색이 FOUND가 아니었을 때의 안내(이슈 #353). */
  groundingNotice?: ChatAnswerFrame['groundingNotice'];
  /** 에러 code 기준 친화 문구(errors.ts resolveChatError 재사용). */
  errorMessage?: string;
}

/** status에 따라 검색 중 안내, 실패 안내, 또는 접이식 근거 목록을 렌더링한다. 근거가 0건이고
 * 소프트 필터링도 없으면 빈 패널로 화면을 차지하지 않도록 아무것도 표시하지 않는다. */
export function CitationsPanel({
  state,
  threadId,
  align = 'start',
  onJumpToMessage,
  seekingMessageId = null,
}: {
  state: CitationsState;
  /** 지금 보는 방. 기억을 누가 어디서 남겼는지 묻는 데 쓴다(이슈 #541). */
  threadId?: string;
  /** end면 패널과 버튼 줄을 오른쪽에 붙인다 — 사용자 말풍선 아래에서 목록을 펼쳐도 버튼이 말풍선을 따라 움직이지 않게 한다(이슈 #443). */
  align?: 'start' | 'end';
  /** 방 대화 출처를 누르면 그 메시지로 이동한다(이슈 #531). 없으면 항목을 누를 수 없다. */
  onJumpToMessage?: (messageId: string) => void;
  /** 이전 대화를 이어 불러오며 찾고 있는 메시지. */
  seekingMessageId?: string | null;
}) {
  const [documentsExpanded, setDocumentsExpanded] = useState(false);
  const [knowledgeExpanded, setKnowledgeExpanded] = useState(false);
  const [webExpanded, setWebExpanded] = useState(false);
  const [conversationExpanded, setConversationExpanded] = useState(false);
  const documentsListId = useId();
  const knowledgeListId = useId();
  const webListId = useId();
  const conversationListId = useId();

  if (state.status === 'loading') {
    return (
      <div className="flex items-center gap-1.5 text-xs text-muted-foreground px-2 py-1">
        <span className="animate-spin">
          <LoaderIcon size={12} />
        </span>
        근거 검색 중...
      </div>
    );
  }

  // 근거 조회 실패는 화면에 표시하지 않는다(채팅은 그대로 진행).
  const citations = state.citations ?? [];
  const documents = citations.filter(
    (citation) => citationKind(citation) === DOCUMENT_CITATION,
  );
  const knowledge = citations.filter(
    (citation) => citationKind(citation) === KNOWLEDGE_CITATION,
  );
  const web = citations.filter(
    (citation) => citationKind(citation) === WEB_CITATION,
  );
  const conversation = citations.filter(
    (citation) => citationKind(citation) === CONVERSATION_CITATION,
  );
  const memories = citations.filter(
    (citation) => citationKind(citation) === MEMORY_CITATION,
  );
  const noticeText = groundingNoticeText(state.groundingNotice ?? null);
  if (
    documents.length === 0 &&
    knowledge.length === 0 &&
    web.length === 0 &&
    conversation.length === 0 &&
    memories.length === 0 &&
    !state.restrictedResultsOmitted &&
    noticeText === null
  ) {
    return null;
  }
  const queries = webQueries(web);

  return (
    // relative: 링크 뒤의 화면 읽기용 숨김 글자(sr-only, position:absolute)가 이 패널 안에 갇히게 한다. 기준 요소가 없으면 대화창 바깥 기준으로
    // 놓여 페이지 전체의 스크롤 높이를 늘리고, 브라우저 창 오른쪽에 스크롤바가 생긴다(이슈 #443).
    <div
      className={`relative text-xs w-fit max-w-full ${align === 'end' ? 'self-end' : ''}`}
    >
      {(documents.length > 0 ||
        knowledge.length > 0 ||
        web.length > 0 ||
        conversation.length > 0) && (
        <div
          className={`flex flex-wrap items-center ${align === 'end' ? 'justify-end' : ''}`}
        >
          {documents.length > 0 && (
            <PanelToggle
              expanded={documentsExpanded}
              onToggle={() => setDocumentsExpanded((prev) => !prev)}
              controls={documentsListId}
              icon={<FileIcon size={12} />}
            >
              근거 검색됨 ({documents.length}건)
            </PanelToggle>
          )}
          {knowledge.length > 0 && (
            <PanelToggle
              expanded={knowledgeExpanded}
              onToggle={() => setKnowledgeExpanded((prev) => !prev)}
              controls={knowledgeListId}
              icon={<Folder size={12} />}
            >
              서류철 ({knowledge.length}건)
            </PanelToggle>
          )}
          {web.length > 0 && (
            <PanelToggle
              expanded={webExpanded}
              onToggle={() => setWebExpanded((prev) => !prev)}
              controls={webListId}
              icon={<GlobeIcon size={12} />}
            >
              웹 출처 ({web.length}건)
            </PanelToggle>
          )}
          {conversation.length > 0 && (
            <PanelToggle
              expanded={conversationExpanded}
              onToggle={() => setConversationExpanded((prev) => !prev)}
              controls={conversationListId}
              icon={<MessageIcon size={12} />}
            >
              방 대화 ({conversation.length}건)
            </PanelToggle>
          )}
        </div>
      )}

      <AnimatePresence initial={false}>
        {documentsExpanded && documents.length > 0 && (
          <motion.div
            id={documentsListId}
            initial={{ height: 0, opacity: 0 }}
            animate={{ height: 'auto', opacity: 1 }}
            exit={{ height: 0, opacity: 0 }}
            transition={{ duration: 0.15 }}
            className="flex flex-col gap-2 px-2 pb-2 max-w-md overflow-hidden"
          >
            <p className={SECTION_HEADING}>방 문서 근거</p>
            <div className="min-w-0">
              <ul className={`${LIST_SCROLL} flex min-w-0 flex-col gap-2`}>
                {documents.map((citation, index) => (
                  <DocumentSourceItem
                    key={citationKey(citation) ?? `document-${index}`}
                    citation={citation}
                    title={citation.title}
                    accent="border-l-sky-500/70"
                  />
                ))}
              </ul>
            </div>
          </motion.div>
        )}
      </AnimatePresence>

      <AnimatePresence initial={false}>
        {knowledgeExpanded && knowledge.length > 0 && (
          <motion.div
            id={knowledgeListId}
            initial={{ height: 0, opacity: 0 }}
            animate={{ height: 'auto', opacity: 1 }}
            exit={{ height: 0, opacity: 0 }}
            transition={{ duration: 0.15 }}
            className="flex flex-col gap-2 px-2 pb-2 max-w-md overflow-hidden"
          >
            <p className={SECTION_HEADING}>서류철</p>
            <ul className={`${LIST_SCROLL} flex min-w-0 flex-col gap-2`}>
              {knowledge.map((citation, index) => (
                <DocumentSourceItem
                  key={citationKey(citation) ?? `knowledge-${index}`}
                  citation={citation}
                  title={knowledgeTitle(citation)}
                  accent="border-l-amber-500/70"
                />
              ))}
            </ul>
          </motion.div>
        )}
      </AnimatePresence>

      <AnimatePresence initial={false}>
        {webExpanded && web.length > 0 && (
          <motion.div
            id={webListId}
            initial={{ height: 0, opacity: 0 }}
            animate={{ height: 'auto', opacity: 1 }}
            exit={{ height: 0, opacity: 0 }}
            transition={{ duration: 0.15 }}
            className="flex flex-col gap-2 px-2 pb-2 max-w-md overflow-hidden"
          >
            <p className={SECTION_HEADING}>웹 출처</p>
            {queries.length > 0 && (
              <div className="text-muted-foreground [overflow-wrap:anywhere]">
                검색어: {queries.map((query) => `“${query}”`).join(', ')}
              </div>
            )}
            <ul className={`${LIST_SCROLL} flex min-w-0 flex-col gap-2`}>
              {web.map((citation, index) => (
                <WebSourceItem
                  key={citationKey(citation) ?? `web-${index}`}
                  citation={citation}
                />
              ))}
            </ul>
          </motion.div>
        )}
      </AnimatePresence>

      <AnimatePresence initial={false}>
        {conversationExpanded && conversation.length > 0 && (
          <motion.div
            id={conversationListId}
            initial={{ height: 0, opacity: 0 }}
            animate={{ height: 'auto', opacity: 1 }}
            exit={{ height: 0, opacity: 0 }}
            transition={{ duration: 0.15 }}
            className="flex flex-col gap-2 px-2 pb-2 max-w-md overflow-hidden"
          >
            <p className={SECTION_HEADING}>방 대화</p>
            <ul className={`${LIST_SCROLL} flex min-w-0 flex-col gap-2`}>
              {conversation.map((citation, index) => (
                <ConversationSourceItem
                  key={citationKey(citation) ?? `conversation-${index}`}
                  citation={citation}
                  seeking={
                    seekingMessageId !== null &&
                    citation.msgId === seekingMessageId
                  }
                  onJump={onJumpToMessage}
                />
              ))}
            </ul>
          </motion.div>
        )}
      </AnimatePresence>

      {memories.length > 0 && (
        <MemoryCitations threadId={threadId} citations={memories} />
      )}

      {state.restrictedResultsOmitted && (
        <div className="flex items-center gap-1.5 text-muted-foreground px-2 py-1">
          <LockIcon size={12} />
          일부 문서는 접근 권한이 없어 결과에서 제외되었습니다.
        </div>
      )}

      {noticeText && (
        <div className="flex items-center gap-1.5 text-muted-foreground px-2 py-1">
          <InfoIcon size={12} />
          {noticeText}
        </div>
      )}
    </div>
  );
}

/** 펼친 목록 위의 구역 이름. 방 문서 근거와 웹 출처를 함께 펼쳐도 어디서 바뀌는지 알 수 있게 한다(이슈 #443). */
const SECTION_HEADING =
  'text-[11px] font-semibold tracking-wide text-muted-foreground';

/** 목록이 길어도(웹 출처는 최대 20건) 화면을 다 차지하지 않게 안에서 스크롤한다. */
const LIST_SCROLL = 'max-h-80 overflow-y-auto';

/** 발췌를 이만큼(글자 수)을 넘거나 줄이 이만큼 넘으면 3줄까지만 보이고 "더 보기"를 둔다. 줄 수는 화면 폭에 따라 달라 글자 수로 가늠한다. */
const SNIPPET_LONG_CHARS = 140;
const SNIPPET_LONG_LINES = 3;

/** 방 문서나 서류철에서 찾은 근거 한 건. 위치와 관련도에는 이름표를 붙인다 — "(66%)"만으로는 무엇인지 알 수 없다(이슈 #443). */
function DocumentSourceItem({
  citation,
  title,
  accent,
}: {
  citation: Citation;
  title: string;
  /** 왼쪽 줄의 색. 종류마다 다르다. */
  accent: string;
}) {
  // 예전 답변에는 낱말로 찾은 점수가 남아 있다. 그 점수는 1을 넘을 수 있어 관련도로 읽을 수 없다.
  const hasRelevance = citation.score > 0 && citation.score <= 1;
  const meta = [
    formatLoc(citation.loc),
    hasRelevance && `관련도 ${Math.round(citation.score * 100)}%`,
  ]
    .filter(Boolean)
    .join(' · ');
  return (
    <li
      className={`min-w-0 rounded-md border border-l-2 ${accent} bg-muted/40 p-2 text-muted-foreground [overflow-wrap:anywhere]`}
    >
      <div className="font-medium text-foreground">{title}</div>
      <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-[11px]">
        {meta}
        <CitationGrade citation={citation} />
      </div>
      <Snippet text={plainSnippet(citation.snippet)} />
    </li>
  );
}

/** 서류철의 `재무팀 · 예산 편성 규정 (v3)`. 노드와 버전은 답할 때의 값이다(이슈 #537). */
function knowledgeTitle({ node, title, version }: Citation): string {
  return `${node ? `${node} · ` : ''}${title}${version ? ` (v${version})` : ''}`;
}

/** 방 문서·서류철 발췌. 길면 3줄까지만 보이고 "더 보기"로 펼친다 — 청크 본문 전체가 한 항목으로 화면 절반을 차지하지 않게 한다. */
function Snippet({ text }: { text: string }) {
  const [expanded, setExpanded] = useState(false);
  if (text === '') return null;
  const long =
    text.length > SNIPPET_LONG_CHARS ||
    text.split('\n').length > SNIPPET_LONG_LINES;
  return (
    <div>
      <div
        className={`whitespace-pre-line ${long && !expanded ? 'line-clamp-3' : ''}`}
      >
        {text}
      </div>
      {long && (
        <button
          type="button"
          onClick={() => setExpanded((prev) => !prev)}
          aria-expanded={expanded}
          className="mt-0.5 rounded px-0.5 text-[11px] underline underline-offset-2 hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          {expanded ? '접기' : '더 보기'}
        </button>
      )}
    </div>
  );
}

/** 근거 목록 하나를 접고 펴는 버튼. 누름 영역은 최소 높이를 두고, 키보드 포커스는 링으로 보인다. */
function PanelToggle({
  expanded,
  onToggle,
  controls,
  icon,
  children,
}: {
  expanded: boolean;
  onToggle: () => void;
  controls: string;
  icon: ReactNode;
  children: ReactNode;
}) {
  return (
    <button
      type="button"
      onClick={onToggle}
      aria-expanded={expanded}
      // 접힌 동안엔 목록이 화면에 없다 — 없는 id를 가리키지 않게 펼쳤을 때만 잇는다.
      aria-controls={expanded ? controls : undefined}
      className="flex min-h-8 items-center gap-1 rounded-md px-2 py-1 text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
    >
      <span aria-hidden="true" className="flex">
        {icon}
      </span>
      {children}
      <span
        aria-hidden="true"
        className={`transition-transform duration-150 ${expanded ? 'rotate-180' : ''}`}
      >
        <ChevronDownIcon size={12} />
      </span>
    </button>
  );
}

/**
 * 웹 출처 한 건 — 제목(http·https면 새 탭 링크)·읽음 표시, 그 아래 줄에 도메인, 요약. 제목·요약은 웹 페이지가 정한 글자라
 * 방향 바꾸기 문자를 빼고, 공백 없는 긴 주소도 줄을 바꾼다. 도메인은 퓨니코드(xn--) 그대로 둔다 — 비슷하게 생긴
 * 다른 글자로 꾸민 도메인이 진짜처럼 보이지 않게. 도메인은 제목과 다른 줄에 둬서 긴 제목의 일부로 읽히지 않게 한다(이슈 #443).
 * 링크에 마우스를 올리면 실제 주소가 보인다. 제목이 없어 도메인을 제목으로 쓴 경우엔 도메인을 한 번만 보인다.
 * 링크는 터치 화면에서도 알아보게 늘 옅은 밑줄을 긋는다.
 * "읽음"은 AI가 이 페이지 본문을 직접 읽었다는 표시라, 검색 결과만 본 출처와 구분되게 색을 입히고 눈 아이콘을 붙인다.
 */
function WebSourceItem({ citation }: { citation: Citation }) {
  const href = safeWebUrl(citation.url);
  const host = hostOf(citation.url);
  const title = withoutDisguising(
    citation.title || host || readableUrl(citation.url ?? ''),
  );
  return (
    <li className="min-w-0 rounded-md border border-l-2 border-l-emerald-500/70 bg-muted/40 p-2 text-muted-foreground [overflow-wrap:anywhere]">
      <div className="font-medium text-foreground">
        {href ? (
          <a
            href={href}
            title={href}
            target="_blank"
            rel="noopener noreferrer"
            className="underline decoration-muted-foreground/40 underline-offset-2 hover:decoration-foreground"
          >
            {title}
            <span className="sr-only"> (새 탭에서 열림)</span>
          </a>
        ) : (
          title
        )}
        {citation.read && (
          <span
            title="AI가 이 페이지 본문을 읽었습니다"
            className="ml-1.5 inline-flex items-center gap-0.5 rounded border border-emerald-600/50 bg-emerald-500/10 px-1.5 py-0.5 align-middle text-xs font-normal text-emerald-800 dark:border-emerald-400/50 dark:text-emerald-200"
          >
            <EyeIcon size={11} />
            읽음
          </span>
        )}
      </div>
      {host && !sameHost(title, host) && (
        <div
          data-source-host
          className="my-0.5 text-xs font-medium text-emerald-700 dark:text-emerald-300"
        >
          {host}
        </div>
      )}
      {citation.snippet && <div>{withoutDisguising(citation.snippet)}</div>}
    </li>
  );
}

/**
 * 방 대화 출처 한 건(이슈 #531) — 누가 언제 한 말인지와 발췌. 누르면 그 메시지로 이동한다. 아직 불러오지 않은 과거면 찾는 동안
 * 표시를 바꾼다(소리로는 방이 알린다). 이름과 발췌는 사람이 쓴 글이라 방향 바꾸기 문자를 뺀다 — 줄바꿈은 남긴다.
 */
function ConversationSourceItem({
  citation,
  seeking,
  onJump,
}: {
  citation: Citation;
  seeking: boolean;
  onJump?: (messageId: string) => void;
}) {
  const messageId = citation.msgId;
  const body = (
    <>
      <span className="block font-medium text-foreground">
        {withoutDisguising(citation.title)}
      </span>
      {citation.snippet && (
        <span className="line-clamp-3 whitespace-pre-line">
          {citation.snippet.split('\n').map(withoutDisguising).join('\n')}
        </span>
      )}
      {seeking && <span className="block text-[11px]">메시지를 찾는 중…</span>}
    </>
  );
  return (
    <li className="min-w-0 rounded-md border border-l-2 border-l-violet-500/70 bg-muted/40 text-muted-foreground [overflow-wrap:anywhere]">
      {messageId && onJump ? (
        <button
          type="button"
          title="이 메시지로 이동"
          onClick={() => onJump(messageId)}
          className="w-full rounded-md p-2 text-left hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
        >
          {body}
        </button>
      ) : (
        <div className="p-2">{body}</div>
      )}
    </li>
  );
}

/** 제목이 곧 도메인인지(www. 제외, 대소문자 무시) — 같으면 도메인 줄을 따로 두지 않는다. */
function sameHost(title: string, host: string): boolean {
  return (
    title
      .trim()
      .toLowerCase()
      .replace(/^www\./, '') === host.toLowerCase()
  );
}
