<#import "template.ftl" as layout>
<@layout.emailLayout>
${kcSanitize(msg("eventRecoveryCodeLoginBodyHtml", event.date, event.ipAddress))?no_esc}
</@layout.emailLayout>
