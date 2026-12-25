import { useEffect, useState } from 'react';
import type { ViState } from '../types';
import { useStompConnected, useStompSubscription } from '../ws/StompProvider';

/** /topic/vi 구독 — 변동성완화장치 상태(정지/해제). */
export function useVi() {
  const [vi, setVi] = useState<ViState | null>(null);
  useStompSubscription<ViState>('/topic/vi', setVi);

  // 끊긴 동안 해제 알림을 놓치면 정지 배너가 계속 남으므로 지운다
  const connected = useStompConnected();
  useEffect(() => { if (!connected) setVi(null); }, [connected]);

  return vi;
}
