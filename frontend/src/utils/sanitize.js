/**
 * 邮件渲染 HTML 的前端安全处理（F-1）。
 *
 * 两份职责，各自独立、互为纵深（后端渲染层另有独立白名单，见 B-3）：
 *  1. href/src 协议白名单：仅 http/https/mailto/tel 允许，其余（javascript:、
 *     data:、vbscript: 等）剥掉属性值置空。大小写与空白/控制字符绕写一律归一后判断。
 *  2. <script>/<style> 剥离：预览 iframe 已在 sandbox 中（不含 allow-scripts），
 *     这里再做一层，防止以纯文本形式泄露进渲染 HTML。
 *
 * 用 DOMParser 处理而非正则：正则无法可靠剥离嵌套/转义属性。
 */

/** 允许的链接协议（小写、去空白后比对）。空串（相对链接/锚点）也放行 */
const ALLOWED_PROTOCOLS = ['http:', 'https:', 'mailto:', 'tel:']

/** 取出属性值的小写归一形态，用于协议判定 */
function normalizedAttr(value) {
  return String(value || '')
    // 先剥掉控制字符与空白，防 javascript&#58; 之类的绕写
    .replace(/[\u0000-\u0020\u007f]+/g, '')
    .trim()
    .toLowerCase()
}

/** 单一 href/src 是否通过协议白名单 */
export function isSafeUrl(value) {
  const v = normalizedAttr(value)
  if (v === '' || v.startsWith('#')) return true // 空 / 页内锚点放行
  // 站内相对路径（上传的素材就是这种：/api/assets/20261210/xxx.png）。
  // 不含 scheme，不可能是 javascript:/data:，必须放行 —— 否则预览与实发不一致：
  // 后端 safeHref 放行以 / 开头的路径，前端这里若拒掉，预览里图片就没有 src。
  if (v.startsWith('/')) return true
  const proto = v.split(':')[0] + ':'
  return ALLOWED_PROTOCOLS.includes(proto)
}

/**
 * 清洗整段渲染 HTML：
 *  - 所有 [href]/[src] 属性不通过白名单时置空（null 会删掉属性）；
 *  - 移除 <script>/<style> 及 on* 事件属性（事件属性即使无脚本执行也应清掉）。
 * 返回 { html, stripped: 清洗掉的可疑属性/标签数 }。
 */
export function sanitizeRenderedHtml(html) {
  if (!html) return { html: html || '', stripped: 0 }
  const doc = new DOMParser().parseFromString(String(html), 'text/html')
  let stripped = 0

  doc.querySelectorAll('[href], [src]').forEach((el) => {
    for (const attr of ['href', 'src']) {
      if (el.hasAttribute(attr)) {
        const v = el.getAttribute(attr)
        if (!isSafeUrl(v)) {
          el.removeAttribute(attr)
          stripped++
        }
      }
    }
  })

  // 事件属性一律剥掉（无 JS 执行环境下不构成直接威胁，但保持输出干净）
  doc.querySelectorAll('*').forEach((el) => {
    for (const attr of Array.from(el.attributes || [])) {
      if (/^on/i.test(attr.name)) {
        el.removeAttribute(attr.name)
        stripped++
      }
    }
  })

  doc.querySelectorAll('script, style').forEach((el) => {
    el.remove()
    stripped++
  })

  const body = doc.body
  const cleaned = '<!DOCTYPE html><html><head><meta charset="UTF-8"></head><body>'
    + (body ? body.innerHTML : '') + '</body></html>'
  return { html: cleaned, stripped }
}
