/** 실 BFF 설정 시 비활성화되는 방 문서와 회의 기록, 거기서 보낸 기억의 개발 목업이다. */
import { isMockMode } from '@/lib/api/config';
import { sharedMeetingsMock } from '@/mocks/meetings';
import { sharedThreadDocumentsMock } from '@/mocks/thread-documents';

export const runtime = 'nodejs';
async function handle(
  request: Request,
  context: { params: Promise<{ segments: string[] }> },
) {
  if (!isMockMode()) return new Response(null, { status: 404 });
  try {
    const { segments } = await context.params;
    return ['meetings', 'memories'].includes(segments[1])
      ? await sharedMeetingsMock().handle(request, segments)
      : await sharedThreadDocumentsMock().handle(request, segments);
  } catch {
    return new Response(null, { status: 400 });
  }
}
export { handle as GET, handle as POST, handle as PUT, handle as DELETE };
