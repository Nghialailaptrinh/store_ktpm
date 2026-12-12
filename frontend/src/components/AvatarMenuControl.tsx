/* eslint-disable @next/next/no-img-element */
'use client';

import { useEffect, useState } from 'react';
import {
  deleteMyAvatar,
  getMyAvatar,
  uploadMyAvatarWithValetKey,
} from '@/features/auth/api/avatarApi';

export default function AvatarMenuControl({ fallbackInitial }: { fallbackInitial: string }) {
  const [avatarUrl, setAvatarUrl] = useState<string | null>(null);
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  useEffect(() => {
    let active = true;
    getMyAvatar()
      .then((res) => {
        if (active) setAvatarUrl(res.url ?? null);
      })
      .catch(() => {
        // Ignore when unauthenticated or storage disabled in basic profile
      });
    return () => {
      active = false;
    };
  }, []);

  const handleUpload = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    e.target.value = '';
    setBusy(true);
    setErr(null);
    try {
      const updated = await uploadMyAvatarWithValetKey(file);
      setAvatarUrl(updated.url ?? null);
      setOpen(false);
    } catch (error) {
      setErr(error instanceof Error ? error.message : 'Tải ảnh đại diện thất bại');
    } finally {
      setBusy(false);
    }
  };

  const handleDelete = async () => {
    setBusy(true);
    setErr(null);
    try {
      await deleteMyAvatar();
      setAvatarUrl(null);
      setOpen(false);
    } catch (error) {
      setErr(error instanceof Error ? error.message : 'Xóa ảnh đại diện thất bại');
    } finally {
      setBusy(false);
    }
  };

  return (
    <span style={{ position: 'relative', display: 'inline-flex', alignItems: 'center' }}>
      <button
        type="button"
        title="Ảnh đại diện cá nhân"
        data-testid="avatar-trigger"
        onClick={() => setOpen((v) => !v)}
        style={{
          width: '30px',
          height: '30px',
          borderRadius: '50%',
          border: '1px solid #cbd5e1',
          padding: 0,
          overflow: 'hidden',
          cursor: 'pointer',
          background: '#e2e8f0',
          display: 'inline-flex',
          alignItems: 'center',
          justifyContent: 'center',
          fontWeight: 600,
          fontSize: '13px',
        }}
      >
        {avatarUrl ? (
          <img
            src={avatarUrl}
            alt="Avatar"
            style={{ width: '100%', height: '100%', objectFit: 'cover' }}
          />
        ) : (
          fallbackInitial
        )}
      </button>
      {open && (
        <div
          style={{
            position: 'absolute',
            right: 0,
            top: '36px',
            background: '#fff',
            border: '1px solid #cbd5e1',
            borderRadius: '8px',
            padding: '10px',
            minWidth: '190px',
            zIndex: 900,
            boxShadow: '0 6px 18px rgba(15,23,42,0.12)',
          }}
        >
          <label
            style={{
              display: 'block',
              fontSize: '13px',
              cursor: busy ? 'not-allowed' : 'pointer',
              color: '#2563eb',
              marginBottom: '6px',
            }}
          >
            {busy ? 'Đang tải...' : 'Đổi ảnh đại diện'}
            <input
              type="file"
              accept="image/png,image/jpeg,image/webp"
              disabled={busy}
              onChange={handleUpload}
              style={{ display: 'none' }}
            />
          </label>
          {avatarUrl && (
            <button
              type="button"
              disabled={busy}
              onClick={handleDelete}
              style={{ fontSize: '12px', color: '#dc2626', background: 'none', border: 'none', cursor: 'pointer', padding: 0 }}
            >
              Gỡ ảnh đại diện
            </button>
          )}
          {err && <div style={{ color: '#dc2626', fontSize: '12px', marginTop: '4px' }}>{err}</div>}
        </div>
      )}
    </span>
  );
}
