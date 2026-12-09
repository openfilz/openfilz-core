package org.openfilz.dms.config;

public interface RestApiVersion {

    String API_VERSION = "v1";
    String API_PREFIX = "/api/" + API_VERSION;

    String ENDPOINT_AUDIT = "/audit";
    String ENDPOINT_INTEGRITY = "/integrity";
    String ENDPOINT_DASHBOARD = "/dashboard";
    String ENDPOINT_SETTINGS = "/settings";

    String ENDPOINT_DOCUMENTS = "/documents";
    String ENDPOINT_SUGGESTIONS = "/suggestions";
    String ENDPOINT_FAVORITES = "/favorites";
    String ENDPOINT_FILES = "/files";
    String ENDPOINT_FOLDERS = "/folders";
    String ENDPOINT_RECYCLE_BIN = "/recycle-bin";

    String ENDPOINT_ONLYOFFICE = "/onlyoffice";
    String ENDPOINT_THUMBNAILS = "/thumbnails";
    String ENDPOINT_TUS = "/tus";
    String ENDPOINT_AI = "/ai";
    String ENDPOINT_SIGNATURES = "/signatures";
    String ENDPOINT_SIGNATURE_TEMPLATES = "/signature-templates";
    String ENDPOINT_PUBLIC_SIGNATURES = "/public/signatures";
    String ENDPOINT_PDF = "/pdf";
    String ENDPOINT_WORKFLOWS = "/workflows";
    /** The caller's own storage quota. */
    String ENDPOINT_QUOTAS = "/quotas";
    /** Storage quota administration (ADMIN). */
    String ENDPOINT_ADMIN_QUOTAS = "/admin/quotas";
}
