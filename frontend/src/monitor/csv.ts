// 全部字段加引号，防止位置名称、账号等文本被表格程序作为公式打开。
export function downloadCsv(name: string, rows: unknown[][]) {
  const escape = (value: unknown) => {
    const text = String(value ?? '')
    const safe = typeof value === 'string' && /^[\s=+@-]/.test(text) ? "'" + text : text
    return '"' + safe.replaceAll('"','""') + '"'
  }
  const csv = rows.map(row => row.map(escape).join(',')).join('\r\n')
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob(['\uFEFF',csv], {type:'text/csv;charset=utf-8'}))
  link.download = name
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}
