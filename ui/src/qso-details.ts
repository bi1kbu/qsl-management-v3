export interface QsoDetailsInput {
  operator?: string | null
  ownerCallsign?: string | null
  qsoDateOff?: string | null
  timeOff?: string | null
  submode?: string | null
  freqRx?: string | null
  bandRx?: string | null
  rstSent?: string | null
  rstRcvd?: string | null
  name?: string | null
  age?: string | null
  comment?: string | null
  notes?: string | null
  qslmsg?: string | null
  qslVia?: string | null
  propMode?: string | null
  satMode?: string | null
  satName?: string | null
  contestId?: string | null
  srx?: string | null
  stx?: string | null
  arrlSect?: string | null
  cnty?: string | null
  cont?: string | null
  cqz?: string | null
  dxcc?: string | null
  iota?: string | null
  ituz?: string | null
  pfx?: string | null
  state?: string | null
  tenTen?: string | null
  qthIntl?: string | null
  addressIntl?: string | null
  myCityIntl?: string | null
  myRigIntl?: string | null
  myAntennaIntl?: string | null
  rigIntl?: string | null
  nameIntl?: string | null
  commentIntl?: string | null
  notesIntl?: string | null
  qslmsgIntl?: string | null
  myAntennaLength?: string | null
  myFeedlineLength?: string | null
  antennaLength?: string | null
  feedlineLength?: string | null
}

// Labels describe optional facts; validation and enumeration definitions remain on the server.
export const qsoDetailFields = [
  { key: 'operator', label: '操作员呼号', type: 'text' },
  { key: 'ownerCallsign', label: '台站所有者呼号', type: 'text' },
  { key: 'qsoDateOff', label: '结束日期（UTC）', type: 'date' },
  { key: 'timeOff', label: '结束时间（UTC）', type: 'time' },
  { key: 'submode', label: '子模式', type: 'text' },
  { key: 'freqRx', label: '接收频率（MHz）', type: 'text', inputmode: 'decimal' },
  { key: 'bandRx', label: '接收波段', type: 'text' },
  { key: 'rstSent', label: '发出信号报告', type: 'text' },
  { key: 'rstRcvd', label: '收到信号报告', type: 'text' },
  { key: 'name', label: '对方姓名', type: 'text' },
  { key: 'age', label: '对方年龄（岁）', type: 'text', inputmode: 'decimal' },
  { key: 'comment', label: '通联说明', type: 'text' },
  { key: 'notes', label: '我方笔记', type: 'textarea' },
  { key: 'qslmsg', label: '制卡附言', type: 'textarea' },
  { key: 'qslVia', label: 'QSL 路由', type: 'text' },
  { key: 'myAntennaLength', label: '我方天线长度（米）', type: 'text', inputmode: 'decimal' },
  { key: 'myFeedlineLength', label: '我方馈线长度（米）', type: 'text', inputmode: 'decimal' },
  { key: 'antennaLength', label: '对方天线长度（米）', type: 'text', inputmode: 'decimal' },
  { key: 'feedlineLength', label: '对方馈线长度（米）', type: 'text', inputmode: 'decimal' },
  { key: 'propMode', label: '传播模式', type: 'text' },
  { key: 'satMode', label: '卫星模式', type: 'text' },
  { key: 'satName', label: '卫星名称', type: 'text' },
  { key: 'contestId', label: '竞赛标识', type: 'text' },
  { key: 'srx', label: '接收序号', type: 'text', inputmode: 'decimal' },
  { key: 'stx', label: '发送序号', type: 'text', inputmode: 'decimal' },
  { key: 'arrlSect', label: 'ARRL 分区', type: 'text' },
  { key: 'cnty', label: '次级行政区', type: 'text' },
  { key: 'cont', label: '洲', type: 'text' },
  { key: 'cqz', label: 'CQ 分区', type: 'text', inputmode: 'decimal' },
  { key: 'dxcc', label: 'DXCC 代码', type: 'text', inputmode: 'decimal' },
  { key: 'iota', label: 'IOTA 标识', type: 'text' },
  { key: 'ituz', label: 'ITU 分区', type: 'text', inputmode: 'decimal' },
  { key: 'pfx', label: '呼号前缀', type: 'text' },
  { key: 'state', label: '一级行政区', type: 'text' },
  { key: 'tenTen', label: 'Ten-Ten 编号', type: 'text', inputmode: 'decimal' },
  { key: 'qthIntl', label: '国际来源 · QTH', type: 'text' },
  { key: 'addressIntl', label: '国际来源 · 地址', type: 'textarea' },
  { key: 'myCityIntl', label: '国际来源 · 我方城市', type: 'text' },
  { key: 'myRigIntl', label: '国际来源 · 我方设备', type: 'text' },
  { key: 'myAntennaIntl', label: '国际来源 · 我方天线', type: 'text' },
  { key: 'rigIntl', label: '国际来源 · 对方设备', type: 'text' },
  { key: 'nameIntl', label: '国际来源 · 姓名', type: 'text' },
  { key: 'commentIntl', label: '国际来源 · 通联说明', type: 'text' },
  { key: 'notesIntl', label: '国际来源 · 笔记', type: 'textarea' },
  { key: 'qslmsgIntl', label: '国际来源 · 制卡附言', type: 'textarea' },
] as const
