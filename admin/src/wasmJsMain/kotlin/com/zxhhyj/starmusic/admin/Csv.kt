@file:OptIn(ExperimentalWasmJsInterop::class)

package com.zxhhyj.starmusic.admin

import kotlin.js.ExperimentalWasmJsInterop

/**
 * 让浏览器把文本内容作为文件下载。
 *
 * 用 Blob + 临时 `<a download>`：不依赖任何新库，也不把内容塞进 URL。
 * 返回 false 表示浏览器拒绝（此时调用方仍会把 CSV 放进可选中的文本框兜底）。
 */
@JsFun("""(filename, content) => {
  try {
    const blob = new Blob([content], { type: 'text/csv;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    return true;
  } catch (e) {
    return false;
  }
}""")
internal external fun downloadTextFile(filename: String, content: String): Boolean
