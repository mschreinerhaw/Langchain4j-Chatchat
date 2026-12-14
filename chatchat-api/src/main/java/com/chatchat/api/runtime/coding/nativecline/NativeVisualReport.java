package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.UserAssetService;
import com.chatchat.api.runtime.coding.evidence.VisualReportArtifacts;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.coding.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Presentation projection of admitted Native files, never a report generator or business verifier. */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="chatchat.runtime.coding.unified",name="enabled",havingValue="true")
public final class NativeVisualReport {
    private final UserAssetService assets;private final ObjectMapper json;
    public NativeVisualReport(UserAssetService assets,ObjectMapper json){this.assets=assets;this.json=json;}
    public static String instruction(Map<String,Object> context){
        return instruction(context,false);
    }
    public static String instruction(Map<String,Object> context,boolean hostSelection){
        if(!VisualReportMode.active(context))return "";
        var presentation=ReportPresentation.read(context);
        var mode=ReportPresentation.outputMode(context);
        if(mode!=ReportPresentation.OutputMode.HTML_JS){
            String format=mode==ReportPresentation.OutputMode.MARKDOWN_PNG
                ? "Write a UTF-8 Markdown REPORT, with figures in the relevant paragraphs as ![description](charts/name.png)."
                : "Write one offline HTML REPORT with local PNG images in the relevant paragraphs and simple responsive CSS. JavaScript is unnecessary.";
            return "\n"+format+(NativeDeliveryPolicy.outputByExtension(context)
                ? " Put final files under output/. Choose a meaningful report name and keep relative PNG links resolvable. "
                : " Put the entry in output/report/ and PNG files below its directory. ")
                +(hostSelection?"Keep referenced files in the signed report directory. ":"Include each referenced PNG as CHART in the delivery selection when required. ")
                +"Use the installed Python Sandbox Matplotlib and its configured fonts for static PNG charts. Reuse the python-data-analysis Skill's static_charts.py when useful. Reuse computed results and existing plotting code. "
                +"Use real evidence; label units, time ranges and statistics. Check relative references before delivery. With insufficient data, explain the gap. "
                +"Preserve structured results and evidence required by the task. Never invent data or produce placeholders. "
                +"If an optional figure fails, keep the findings, explain the gap and remove the broken reference. If a required chart fails, report the incomplete delivery. "
                +(mode==ReportPresentation.OutputMode.MARKDOWN_PNG
                    ?"If a required figure remains unavailable, put <!-- runtime-report-status: partial --> on the first line and explain the missing figure in the report. ":"")
                +"Resolve its definition from the matching visualization Skill before assigning semantic colors; use neutral colors if the definition is unavailable. "
                +"autoCharts=false disables optional plots; explicit chart requests still apply. autoImages controls illustrations independently. Declared visualization scene: "+presentation.getOrDefault("scenario","unspecified")+". Selected style profile: "+presentation.getOrDefault("styleProfile","auto")+". Preferences: "+presentation+"\n";
        }
        if(ReportPresentation.composable(context))return """

            Read the staged report-generation Skill and frozen data supply Catalog. The Skill documents the descriptor and command.
            Write only the narrative and component choices to work/report-description.json using runtime-report-descriptor.v1.
            Use exact authorized Catalog data_ref values. The renderer verifies the snapshot and supplies computed values.
            Run python -B .agents/skills/runtime-image-*-report-generation/scripts/build_report.py --workspace /workspace
            --description /workspace/work/report-description.json --output /workspace/output/report-build as one command.
            Use the renderer's receipt to confirm the build. Inspect its implementation only if a build error requires diagnosis.
            Leave report-build absent until the renderer creates it. Copy the rendered HTML to the assigned delivery directory with a meaningful name.
            Keep the descriptor, intermediate files and build receipt out of the delivery. Deliver the generated HTML as REPORT.
            PDF export is handled by Runtime after the HTML is archived.
            """ + (Boolean.FALSE.equals(ReportPresentation.read(context).get("autoCharts"))
                ? "Optional charts are disabled for this task.\n"
                : "If the builder generated assets/, copy that directory beside report.html. "
                    + (hostSelection ? "" : "Select its files as AUXILIARY in delivery_manifest.json. ") + "\n");
        return "\nThe user enabled interactive HTML report delivery. Deliver exactly one HTML entry as REPORT whenever the available findings can be displayed in HTML. Interactive controls are optional. "+(hostSelection?"Put all referenced JS/CSS/data/image/font files next to the report or in its subdirectories inside the configured report directory.":"Include all referenced JS/CSS/data/image/font files in delivery_manifest.json.")+" Resolve local links relative to the HTML entry directory. The HTML is displayed directly in an opaque sandbox iframe. Use classic scripts (bundle modules first), relative local resource paths, inline scripts/styles or delivered files; no CDN, network requests, external embeds, forms, service workers, nested frames or navigation. Local fetch of delivered JSON/CSV/TXT resources is supported. Do not use dynamic module imports, web workers, absolute workspace URLs or browser authentication. Make the report responsive, readable and interactive where useful; include narrative, source attribution, limitations and actual results inside the HTML. Keep required structured artifacts and computation evidence. For generated chart images, use the advertised html-image-assets Skill and package its local responsive CSS and JavaScript. Fit charts to the report container without distorting them, stack them at narrow widths, and give dense multi-panel figures a full row. Check any interactive controls that the report uses. A text-only or tabular report can still be delivered as HTML. Do not generate a placeholder chart. When charts improve the actual analysis, generate real PNG/SVG or Plotly JSON files using your native tools and deliver them as CHART artifacts. Explain results inside the HTML and reference the actual local chart files. Choose source names, plots and structure yourself. With insufficient or non-numerical evidence, explain the gap instead of inventing charts. Do not fetch the same inputs again only for presentation. Optional charts are not mandatory for ordinary questions or empty data. Honor these presentation preferences (false autoCharts/autoImages disables optional plots/illustrations): "+ReportPresentation.read(context)+". Declared visualization scene: "+ReportPresentation.read(context).getOrDefault("scenario","unspecified")+". Selected style profile: "+ReportPresentation.read(context).getOrDefault("styleProfile","auto")+". The named profile is an output requirement, not a decorative hint. Resolve its definition from matching authorized Skill instructions and reference files before assigning semantic colors. Do not guess an intuitive positive/negative palette or silently replace the selected convention. If its definition is unavailable, use neutral colors and disclose the unresolved convention; describe the selected color convention and its actual data meaning. Apply the profile while generating PNG/SVG/Plotly; a browser cannot recolor a raster artifact. Styling does not authorize tools, financial interpretation or new data. The host registers delivered files for the authenticated report viewer; never use invented URLs or local paths as browser download URLs.\n";
    }
    public Optional<Map<String,Object>> project(KernelDataScope scope,String task,Map<String,Object> context,List<?> rows,List<UserAssetService.File> files){
        var admitted=files.stream().filter(f->"ARTIFACT".equals(f.kind())&&task.equals(f.taskId())&&Objects.equals(scope.runId(),f.runId())).toList();
        if(!VisualReportMode.active(context)&&admitted.stream().noneMatch(file->file.sealedNativeArtifact()
                &&file.sourceRef().contains(":output/")&&file.fileName().toLowerCase(Locale.ROOT).matches(".*\\.(md|html)$")))return Optional.empty();
        Map<?,?> row=rows.size()==1&&rows.get(0) instanceof Map<?,?> value?value:Map.of();
        Map<?,?> raw=row.get("visualReport") instanceof Map<?,?> value?value:Map.of();
        UserAssetService.File markdownEntry=null;
        String markdown=Objects.toString(row.get("reportMarkdown"),"");
        var entries=admitted.stream().filter(NativeCodingTasks::sealedArtifact)
            .sorted(Comparator.comparing(UserAssetService.File::sourceRef).thenComparing(UserAssetService.File::id)).toList();
        for(var entry:entries){
            if(!entry.fileName().toLowerCase(Locale.ROOT).endsWith(".md")||entry.size()>NativeMarkdownReport.MAX_REPORT_BYTES)continue;
            try{
                var content=new String(assets.readTask(scope,task,entry.id()),StandardCharsets.UTF_8);
                if(content.isBlank())continue;
                markdownEntry=entry;
                markdown=content;
                break;
            }catch(RuntimeException unavailable){/* Try the next archived report. */}
        }
        Map<String,Object> htmlDescriptor = null;
        String htmlTitle = null;
        Map<String,Object> originalHtml = null;
        for(var entry:entries){
            if(!entry.fileName().toLowerCase(Locale.ROOT).endsWith(".html"))continue;
            try{
                var descriptor=NativeHtmlReport.descriptor(entry);
                if(originalHtml==null)originalHtml=descriptor;
                if(entry.size()>8L*1024*1024)continue;
                var content=new String(assets.readTask(scope,task,entry.id()),StandardCharsets.UTF_8);
                if(content.isBlank())continue;
                htmlDescriptor=NativeHtmlReport.descriptor(entry);
                var title=Pattern.compile("(?is)<title(?:\\s[^>]*)?>([^<]{1,240})</title>").matcher(content);
                if(title.find())htmlTitle=org.springframework.web.util.HtmlUtils.htmlUnescape(title.group(1).trim());
                break;
            }catch(RuntimeException unavailable){/* The raw download keeps its own integrity check. */}
        }
        if (markdown.isBlank() && htmlDescriptor == null) htmlDescriptor=originalHtml;
        if (markdown.isBlank() && htmlDescriptor == null && !NativeDeliveryPolicy.outputByExtension(context)) return Optional.empty();
        var charts=new ArrayList<Map<String,Object>>();var warnings=new ArrayList<String>();
        for(var file:admitted){
            Map<?,?> declared=Map.of();
            if(raw.get("charts") instanceof List<?> descriptors)for(var candidate:descriptors)if(candidate instanceof Map<?,?> d&&d.get("fileName") instanceof String path&& !path.isBlank() &&(path.equals(file.fileName())||file.sourceRef()!=null&&file.sourceRef().endsWith(":"+path))){declared=d;break;}
            String name=file.fileName().toLowerCase(Locale.ROOT);String kind=name.endsWith(".png")?"png":name.endsWith(".svg")?"svg":name.endsWith(".json")&&"plotly".equals(declared.get("kind"))?"plotly":null;
            if(kind==null)continue;
            String id="native-chart-"+(charts.size()+1),title=Objects.toString(declared.get("title"),file.fileName());
            try{
                if(file.size()>8L*1024*1024)throw new IllegalArgumentException("Chart exceeds presentation budget");
                byte[] bytes=assets.readTask(scope,task,file.id());
                if(kind.equals("png"))VisualReportArtifacts.validatePng(bytes);else if(kind.equals("svg"))VisualReportArtifacts.validateSvg(bytes);else VisualReportArtifacts.validatePlotly(json.readValue(bytes,Object.class));
                charts.add(Map.of("id",id,"title",title,"kind",kind,"caption",Objects.toString(declared.get("caption"),""),"artifact",Map.of("fileId",file.id(),"fileName",file.fileName(),"sha256",file.sha256(),"size",file.size(),"mediaType",kind.equals("png")?"image/png":kind.equals("svg")?"image/svg+xml":"application/json")));
            }catch(Exception invalid){charts.add(Map.of("id",id,"title",title,"kind","unavailable","renderError","CHART_ARTIFACT_REJECTED"));warnings.add("图表文件未通过格式或完整性校验："+file.fileName());}
        }

        if(markdownEntry==null && htmlDescriptor==null && charts.isEmpty() && raw.isEmpty())return Optional.empty();
        var title=Pattern.compile("(?m)^#{1,6}\\s+(.{1,240})$").matcher(markdown);
        var report=new LinkedHashMap<String,Object>();report.put("schemaVersion",VisualReportMode.SCHEMA);report.put("reportMode","visual");report.put("title",htmlTitle != null ? htmlTitle : (title.find()?title.group(1):"图文报告"));report.put("summary","");report.put("markdown",markdown);
        report.put("status",warnings.isEmpty()&&!NativeMarkdownReport.isPartial(markdown)?"SUCCESS":"PARTIAL");report.put("presentation",ReportPresentation.read(context));report.put("metrics",List.of());report.put("tables",List.of());report.put("charts",charts);
        if (htmlDescriptor != null) report.put("htmlReport", htmlDescriptor);
        if(markdownEntry!=null){
            var images=new LinkedHashMap<String,Object>();
            var references=NativeMarkdownReport.references(markdown.getBytes(StandardCharsets.UTF_8));
            var byId=new HashMap<String,UserAssetService.File>();
            for(var file:admitted)byId.put(file.id(),file);
            for(var chart:charts){
                if(!"png".equals(chart.get("kind")) || !(chart.get("artifact") instanceof Map<?,?> artifact))continue;
                var file=byId.get(artifact.get("fileId"));
                String relative=NativeMarkdownReport.relativeImage(markdownEntry,file);
                if(relative!=null&&references.contains(relative))images.put(relative,chart);
            }
            report.put("markdownReport",Map.of("entryFileId",markdownEntry.id(),"images",images));
            if(!images.keySet().containsAll(references))report.put("status","PARTIAL");
        }
        report.put("sections",markdown.isBlank() ? List.of() : List.of(Map.of("id","native-report-body","title","报告正文","narrative",markdown,"chartIds",charts.stream().map(c->c.get("id")).toList(),"tableIds",List.of())));
        report.put("dataSources",row.get("evidenceReferences") instanceof List<?> refs?refs:List.of());report.put("limitations",row.get("limitations") instanceof List<?> values?values:List.of());report.put("validation",Map.of("checks",List.of(),"warnings",warnings));report.put("validationScope","STRUCTURE_AND_OBJECT_INTEGRITY");report.put("businessValidationPassed",false);
        return Optional.of(report);
    }
}
