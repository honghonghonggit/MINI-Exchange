import { useState } from 'react';
import { API_BASE } from '../config';
import './ReplayPanel.css';

interface ReplayResult {
  inputEvents: number;
  regeneratedExecutions: number;
  regeneratedQuantity: number;
  recordedExecutions: number;
  recordedQuantity: number;
  matched: boolean;
  finalBidLevels: number;
  finalAskLevels: number;
  viHalts: number;
}

/**
 * 이벤트 리플레이 패널. 버튼을 누르면 백엔드가 저널에 기록된 명령을 처음 상태부터
 * 다시 실행해 체결·잔고·호가창을 재구성하고, DB에 저장된 값과 대조한 결과를 보여준다.
 */
export function ReplayPanel() {
  const [result, setResult] = useState<ReplayResult | null>(null);
  const [loading, setLoading] = useState(false);

  const runReplay = async () => {
    setLoading(true);
    try {
      const res = await fetch(`${API_BASE}/replay`);
      setResult(res.ok ? await res.json() : null); // 오류 응답을 결과로 그리면 화면 전체가 깨진다
    } catch {
      setResult(null);
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="replay-panel">
      <div className="panel-title">이벤트 리플레이</div>
      <button className="replay-btn" onClick={runReplay} disabled={loading}>
        {loading ? '재생 중…' : '최근 이벤트 재생'}
      </button>
      {result && (
        <div className="replay-result">
          <div>기록된 명령 <b>{result.inputEvents.toLocaleString()}</b>건 재생{result.viHalts > 0 && <> (거래정지 <b>{result.viHalts}</b>회 포함)</>}</div>
          <div>
            재구성 체결 <b>{result.regeneratedExecutions.toLocaleString()}</b>건
            {' / '}저장된 체결 <b>{result.recordedExecutions.toLocaleString()}</b>건
          </div>
          <div className={result.matched ? 'replay-ok' : 'replay-diff'}>
            {result.matched
              ? '✓ 체결·잔고·호가창이 모두 저장된 값과 일치'
              : '△ 저장된 값과 다름 — 서버 로그를 확인하세요'}
          </div>
        </div>
      )}
    </div>
  );
}
