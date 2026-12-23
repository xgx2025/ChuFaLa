const icons: Record<string, string> = {
  晴: '晴天', 晴天: '晴天', 多云: '多云', 阴: '阴天', 阴天: '阴天',
  小雨: '小雨', 中雨: '中雨', 大雨: '大雨',
}

export function weatherIcon(sky?: string) {
  const name = sky?.trim()
  return name && Object.prototype.hasOwnProperty.call(icons, name) ? '/weather/' + icons[name] + '.png' : null
}
