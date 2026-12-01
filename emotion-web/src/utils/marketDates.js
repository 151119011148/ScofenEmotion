const calendar = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' })

export function marketToday(now = new Date()) {
  return calendar.format(now)
}

export function shiftDate(iso, days) {
  const day = new Date(iso + 'T00:00:00Z')
  day.setUTCDate(day.getUTCDate() + days)
  return day.toISOString().slice(0, 10)
}
