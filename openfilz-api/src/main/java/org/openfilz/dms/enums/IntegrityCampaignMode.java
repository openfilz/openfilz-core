package org.openfilz.dms.enums;

/** Which documents an integrity campaign looks at. */
public enum IntegrityCampaignMode {
    /** Every active file. */
    FULL,
    /** A bounded number of files, the ones verified longest ago (or never) first. */
    SAMPLE,
    /** Every active file under one folder, sub-folders included. */
    FOLDER
}
