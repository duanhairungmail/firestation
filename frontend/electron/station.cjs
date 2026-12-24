// 只核对本机站端公开的身份，禁止重定向或从联调目录猜测端口。
async function stationUrl(port, simulation) {
  const value = port ?? (simulation ? '' : '18080')
  if (!/^[0-9]{1,5}$/.test(value) || Number(value) < 1 || Number(value) > 65535) {
    throw Error('FIRE_HTTP_PORT 必须是 1 到 65535 之间的端口号。')
  }
  const base = 'http://127.0.0.1:' + Number(value) + '/'
  let station
  try {
    const response = await fetch(base + 'api/v1/live/station', {
      redirect: 'error', signal: AbortSignal.timeout(5000)
    })
    if (response.status !== 200) throw Error()
    station = await response.json()
  } catch {
    throw Error('无法核验 ' + base + ' 的站点信息。请检查' + (simulation ? '联调' : '正式') + '站端服务和端口。')
  }
  if (typeof station?.stationId !== 'string' || !station.stationId.trim() || typeof station.simulation !== 'boolean') {
    throw Error('站端未提供有效站号或运行类型，已停止启动。')
  }
  if (station.simulation !== simulation) {
    throw Error(simulation ? '联调客户端不能连接正式站。' : '该端口是模拟站。正式入口已停止，请检查正式站端配置。')
  }
  return base
}

module.exports = { stationUrl }
