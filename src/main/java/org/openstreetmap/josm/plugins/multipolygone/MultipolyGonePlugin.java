package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.tr;

import org.openstreetmap.josm.gui.MapFrame;
import org.openstreetmap.josm.gui.preferences.PreferenceSetting;
import org.openstreetmap.josm.plugins.Plugin;
import org.openstreetmap.josm.plugins.PluginInformation;

public class MultipolyGonePlugin extends Plugin {

    /** The same text as in build.gradle, so that one translation does for both. */
    static String getSummary() {
        return tr("Simplify multipolygons, break up areas and unglue them from roads");
    }

    public MultipolyGonePlugin(PluginInformation info) {
        super(info);
    }

    @Override
    public void mapFrameInitialized(MapFrame oldFrame, MapFrame newFrame) {
        if (newFrame != null) {
            newFrame.addToggleDialog(new MultipolyGoneDialog());
        }
    }

    @Override
    public PreferenceSetting getPreferenceSetting() {
        return new MultipolyGonePreferences();
    }
}
