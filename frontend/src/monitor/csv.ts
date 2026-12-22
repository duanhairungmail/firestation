// 全部字段加引号，防止位置名称、账号等文本被表格程序作为公式打开。
export function csvRows(rows: unknown[][]) {
  const escape = (value: unknown) => {
    const text = String(value ?? '')
    const safe = typeof value === 'string' && /^[\s=+@-]/.test(text) ? "'" + text : text
    return '"' + safe.replaceAll('"','""') + '"'
  }
  return rows.map(row => row.map(escape).join(',')).join('\r\n')
}
export function downloadCsv(name: string, rows: unknown[][]) {
  downloadParts(name, [csvRows(rows)])
}
// 分页编码，避免同时驻留所有批次的原始 JSON 和完整 CSV 字符串。
export function downloadParts(name: string, parts: BlobPart[]) {
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob(['\uFEFF',...parts], {type:'text/csv;charset=utf-8'}))
  link.download = name
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}
