// 构建时只读取文件名，浏览器按需加载当天的图标。
const icons = new Set(Object.keys(import.meta.glob('/public/weather/*.png')))

export function weatherIcon(sky?: string) {
  const name = sky?.trim()
  if (!name) return null
  const file = name === '晴' || name === '阴' ? name + '天' : name
  const path = '/weather/' + file + '.png'
  return icons.has('/public' + path) ? path : null
}
