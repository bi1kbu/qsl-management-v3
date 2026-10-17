package com.bi1kbu.qsl;

import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.qso.Qso;
import org.springframework.stereotype.Component;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

@Component
public class QslPlugin extends BasePlugin {
    private final SchemeManager schemes;

    public QslPlugin(PluginContext context, SchemeManager schemes) {
        super(context);
        this.schemes = schemes;
    }

    @Override
    public void start() {
        schemes.register(CallsignInstance.class, indexes -> {
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.ownerUsername", String.class)
                .indexFunc(instance -> instance.getSpec().ownerUsername()));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.ready", String.class)
                .indexFunc(instance -> Boolean.toString(instance.getSpec().ready())));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.blocked", String.class)
                .indexFunc(instance -> Boolean.toString(instance.getSpec().blocked())));
        });
        schemes.register(Activity.class, indexes -> indexes.add(
            IndexSpecs.<Activity, String>single("spec.callsignId", String.class)
                .indexFunc(activity -> activity.getSpec().callsignId())));
        schemes.register(Qso.class, indexes -> indexes.add(
            IndexSpecs.<Qso, String>single("spec.callsignId", String.class)
                .indexFunc(qso -> qso.getSpec().callsignId())));
    }

    @Override
    public void stop() {
        schemes.unregister(schemes.get(Qso.class));
        schemes.unregister(schemes.get(Activity.class));
        schemes.unregister(schemes.get(CallsignInstance.class));
    }
}
