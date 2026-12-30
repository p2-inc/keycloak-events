<#import "template.ftl" as layout>
<@layout.emailLayout>
${kcSanitize(msg("eventAccountRecoveryBodyHtml", event.date, event.ipAddress))?no_esc}
</@layout.emailLayout>
