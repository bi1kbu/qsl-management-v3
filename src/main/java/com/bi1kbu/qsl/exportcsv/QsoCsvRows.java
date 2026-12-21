package com.bi1kbu.qsl.exportcsv;

import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.Qso;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Fixed current QSO facts; protocol conversion and raw imported fields belong to standard exports. */
final class QsoCsvRows {
    private QsoCsvRows() { }

    static final List<String> HEADERS = List.of(
        "通联编号", "呼号实例编号", "活动编号", "活动名称", "通联日期（UTC）", "开始时间（UTC）",
        "我方完整呼号", "对方完整呼号", "对方呼号主体", "模式", "波段", "频率（MHz）",
        "我方QTH", "我方网格", "对方QTH", "对方地址", "对方网格", "我方设备", "我方天线", "我方馈线",
        "我方功率（W 或档位）", "对方设备", "对方天线", "对方馈线", "对方功率（W 或档位）",
        "操作员呼号", "所有者呼号", "结束日期（UTC）", "结束时间（UTC）", "子模式", "接收频率（MHz）", "接收波段",
        "发送信号报告", "接收信号报告", "对方姓名", "对方年龄", "通联评论", "通联备注", "QSL留言", "QSL途径",
        "传播方式", "卫星模式", "卫星名称", "比赛编号", "接收序号", "发送序号", "ARRL分区", "县", "洲",
        "CQ分区", "DXCC实体编号", "IOTA编号", "ITU分区", "呼号前缀", "州或省", "Ten-Ten编号",
        "对方QTH国际文本", "对方地址国际文本", "我方QTH国际文本", "我方设备国际文本", "我方天线国际文本",
        "对方设备国际文本", "对方姓名国际文本", "通联评论国际文本", "通联备注国际文本", "QSL留言国际文本",
        "我方天线长度（m）", "我方馈线长度（m）", "对方天线长度（m）", "对方馈线长度（m）",
        "已删除", "禁止建卡", "审计待完成", "创建人", "创建时间（UTC）", "修改人", "修改时间（UTC）");

    static List<?> row(Qso qso) {
        var s = qso.getSpec();
        var f = s.fields();
        var values = new ArrayList<Object>(Arrays.asList(qso.getMetadata().getName(), s.callsignId(), s.activityId(),
            qso.getActivityName(), f.qsoDate(), f.timeOn(), f.stationCallsign(), f.call(), CallsignSubject.recorded(f),
            f.mode(), f.band(), f.freq(), f.myCity(), f.myGridsquare(), f.qth(), f.address(), f.gridsquare(),
            f.myRig(), f.myAntenna(), f.myFeedline(), f.txPowerText(), f.rig(), f.antenna(), f.feedline(), f.rxPowerText()));
        var d = f.details();
        values.addAll(d == null ? Collections.nCopies(45, null) : Arrays.asList(
            d.operator(), d.ownerCallsign(), d.qsoDateOff(), d.timeOff(), d.submode(), d.freqRx(), d.bandRx(),
            d.rstSent(), d.rstRcvd(), d.name(), d.age(), d.comment(), d.notes(), d.qslmsg(), d.qslVia(),
            d.propMode(), d.satMode(), d.satName(), d.contestId(), d.srx(), d.stx(), d.arrlSect(), d.cnty(), d.cont(),
            d.cqz(), d.dxcc(), d.iota(), d.ituz(), d.pfx(), d.state(), d.tenTen(), d.qthIntl(), d.addressIntl(),
            d.myCityIntl(), d.myRigIntl(), d.myAntennaIntl(), d.rigIntl(), d.nameIntl(), d.commentIntl(),
            d.notesIntl(), d.qslmsgIntl(), d.myAntennaLength(), d.myFeedlineLength(), d.antennaLength(), d.feedlineLength()));
        values.addAll(Arrays.asList(qso.getDeleted(), qso.getCardSuppressed(), qso.getPendingAudit() != null,
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        return values;
    }
}
