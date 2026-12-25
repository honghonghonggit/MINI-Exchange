import { useState } from 'react';
import type { Trade } from '../types';
import { useStompSubscription } from '../ws/StompProvider';

const MAX_TRADES = 50;

export function useTrades() {
  const [trades, setTrades] = useState<Trade[]>([]);

  // 서버는 오래된 것부터 보내고 화면은 최신이 맨 위다
  useStompSubscription<Trade[]>('/topic/trades', (incoming) => {
    setTrades(prev => [...incoming.slice().reverse(), ...prev].slice(0, MAX_TRADES));
  });

  return trades;
}
