package com.dongpiandi.douyintv

// Login-page adaptation retained from EDwinpzy/douyin-tv, MIT license.
internal const val AUTO_OPEN_LOGIN_JS = """
    (() => {
      const visible = (el) => {
        const rect = el.getBoundingClientRect();
        const style = getComputedStyle(el);
        return rect.width > 0 &&
          rect.height > 0 &&
          style.display !== 'none' &&
          style.visibility !== 'hidden';
      };
      const loginButton = () => {
        const e2eButton = document.querySelector('[data-e2e="login-button"]');
        if (
          e2eButton &&
          !e2eButton.disabled &&
          visible(e2eButton)
        ) {
          return e2eButton;
        }
        const candidates = Array.from(
          document.querySelectorAll(
            'button, a, [role="button"], div, span'
          )
        );
        return candidates.find((el) => {
          const text = (el.innerText || '').replace(/\s+/g, '').trim();
          const style = getComputedStyle(el);
          return text === '登录' &&
            !el.disabled &&
            visible(el) &&
            (
              el.tagName === 'BUTTON' ||
              el.tagName === 'A' ||
              el.getAttribute('role') === 'button' ||
              style.cursor === 'pointer'
            );
        }) || null;
      };
      const stop = () => {
        clearInterval(globalThis.__douyinTvAutoLoginTimer);
        globalThis.__douyinTvAutoLoginTimer = null;
      };
      const clickLogin = () => {
        const loginOpen = Array.from(
          document.querySelectorAll(
            '.douyin_login_new_class, [data-e2e="qrcode-login-container"]'
          )
        ).some(visible);
        if (loginOpen) {
          stop();
          return;
        }
        const button = loginButton();
        if (!button) return;
        const now = Date.now();
        if (now - (globalThis.__douyinTvAutoLoginLastClick || 0) < 1_800) return;
        globalThis.__douyinTvAutoLoginLastClick = now;
        try { button.click(); } catch (_) {}
      };
      if (!globalThis.__douyinTvAutoLoginTimer) {
        globalThis.__douyinTvAutoLoginTimer = setInterval(clickLogin, 750);
      }
      clickLogin();
    })();
"""

internal const val LOGIN_MODAL_FIT_JS = """
    (() => {
      const fit = () => {
        const modal = document.querySelector('.douyin_login_new_class');
        if (!modal) return;
        const viewportHeight = Math.max(
          window.innerHeight || 0,
          document.documentElement ? document.documentElement.clientHeight : 0,
          600
        );
        if (document.documentElement) {
          document.documentElement.style.minHeight = viewportHeight + 'px';
        }
        if (document.body) {
          document.body.style.minHeight = viewportHeight + 'px';
        }
        let node = modal.parentElement;
        while (node && node !== document.body) {
          const rect = node.getBoundingClientRect();
          if (rect.height < 2) {
            node.style.setProperty('height', viewportHeight + 'px', 'important');
            node.style.setProperty('min-height', viewportHeight + 'px', 'important');
          }
          node = node.parentElement;
        }
        const modalRect = modal.getBoundingClientRect();
        if (modalRect.height > 0) {
          const desiredTop = Math.max(
            0,
            Math.round((viewportHeight - modalRect.height) / 2)
          );
          const currentMargin = parseFloat(modal.style.marginTop) || 0;
          const shift = Math.round(desiredTop - modalRect.top);
          if (Math.abs(shift) > 2) {
            modal.style.marginTop = (currentMargin + shift) + 'px';
          }
        }
      };
      globalThis.__douyinTvFitLoginModal = fit;
      if (globalThis.__douyinTvFitLoginTimer) {
        clearInterval(globalThis.__douyinTvFitLoginTimer);
      }
      globalThis.__douyinTvFitLoginTimer = setInterval(fit, 500);
    })();
"""

internal const val DESKTOP_LOGIN_JS = """
    (() => {
      const define = (target, property, value) => {
        try {
          Object.defineProperty(target, property, {
            get: () => value,
            configurable: true,
          });
        } catch (_) {}
      };
      define(Navigator.prototype, 'maxTouchPoints', 0);
      define(Navigator.prototype, 'platform', 'Win32');
      define(Navigator.prototype, 'userAgentData', {
        brands: [
          { brand: 'Google Chrome', version: '131' },
          { brand: 'Chromium', version: '131' },
        ],
        mobile: false,
        platform: 'Windows',
      });
      define(Screen.prototype, 'width', 1280);
      define(Screen.prototype, 'height', 720);
      define(Screen.prototype, 'availWidth', 1280);
      define(Screen.prototype, 'availHeight', 720);
    })();
"""

internal const val READ_LOGIN_QR_JS = """
    (hasQr) => {
      const qr = document.querySelector('#douyin_login_comp_scan_code_qrcode') ||
        document.querySelector('[data-e2e="qrcode-login-container"]');
      const modal = qr?.closest('.douyin_login_new_class') ||
        document.querySelector('.douyin_login_new_class') || qr;
      if (!modal) return { state: 'loading' };
      const text = modal.innerText || '';
      if (/安全验证|完成验证/.test(text) && !/扫码登录/.test(text)) return { state: 'verify' };
      if (/已扫码|已扫描|手机上确认|手机确认登录/.test(text)) return { state: 'scanned' };
      if (/二维码已过期|二维码已失效/.test(text)) return { state: 'expired' };
      if (hasQr) return { state: 'ready' };
      if (!qr) return { state: 'loading' };
      const images = qr.matches('img, canvas') ? [qr] : qr.querySelectorAll('img, canvas');
      for (const image of images) {
        const width = image.naturalWidth || image.width;
        const height = image.naturalHeight || image.height;
        if (width < 100 || width !== height || !image.getClientRects().length) continue;
        try {
          if (image.tagName === 'CANVAS') return { state: 'ready', image: image.toDataURL() };
          if (image.src.startsWith('data:image/')) return { state: 'ready', image: image.src };
          const canvas = document.createElement('canvas');
          canvas.width = width;
          canvas.height = height;
          canvas.getContext('2d').drawImage(image, 0, 0);
          return { state: 'ready', image: canvas.toDataURL() };
        } catch (_) {}
      }
      return { state: 'loading' };
    }
"""
