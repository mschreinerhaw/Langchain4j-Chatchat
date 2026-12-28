package com.chatchat.mcpserver.business;

import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class BusinessBrowserRouteTest {
    @Test void acceptsDataWorkbookButNotFormulaOrInvalidZip() throws Exception {
        for(boolean formula:new boolean[]{false,true})try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out=new java.io.ByteArrayOutputStream()){
            var cell=book.createSheet().createRow(0).createCell(0);
            if(formula)cell.setCellFormula("1+1");else cell.setCellValue("test");
            book.write(out);
            assertEquals(!formula,BusinessBrowser.safeWorkbook(java.util.Base64.getEncoder().encodeToString(out.toByteArray())));
        }
        assertFalse(BusinessBrowser.safeWorkbook("UEsDBA=="));
    }

    @Test void visibleCellsAreTextAndScopeIsExplicit() throws Exception {
        var receipt=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        var table=receipt.putObject("table").put("page","2");
        table.putArray("headers").addArray().add("A").add("B");
        table.putArray("rows").addArray().add("0001").add("=1+1");
        BusinessBrowser.visibleWorkbook(receipt);
        assertFalse(receipt.has("table"));
        assertTrue(BusinessBrowser.safeWorkbook(receipt.path("data").asText()));
        try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(
                java.util.Base64.getDecoder().decode(receipt.path("data").asText())))){
            var row=book.getSheetAt(0).getRow(1);
            assertEquals("0001",row.getCell(0).getStringCellValue());
            assertEquals("=1+1",row.getCell(1).getStringCellValue());
            assertTrue(book.getSheetAt(1).getRow(1).getCell(0).getStringCellValue().contains("2"));
        }
    }

    @Test void checksPngContentInsideWorkbook() throws Exception {
        for(boolean valid:new boolean[]{true,false})try(var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                var out=new java.io.ByteArrayOutputStream();var bytes=new java.io.ByteArrayOutputStream()){
            book.createSheet();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2,2,1),"png",bytes);
            book.addPicture(valid?bytes.toByteArray():new byte[60],org.apache.poi.ss.usermodel.Workbook.PICTURE_TYPE_PNG);
            book.write(out);
            assertEquals(valid,BusinessBrowser.safeWorkbook(java.util.Base64.getEncoder().encodeToString(out.toByteArray())));
        }
    }

    @Test void legacyEntriesAreExplicitAndIsolated(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var store=new BusinessStore(null,null,dir.resolve("key").toString());
        String url="http://internal:8080/page";
        assertThrows(IllegalArgumentException.class,()->store.legacyWorker(url));
        Path workers=java.nio.file.Files.createDirectory(dir.resolve("workers"));
        java.nio.file.Files.writeString(workers.resolve("entries"),"a="+url+"\nb="+url+"#/login");
        assertEquals(workers.resolve("a/browser.sock"),store.legacyWorker(url));
        assertEquals(workers.resolve("b/browser.sock"),store.legacyWorker(url+"#/login"));
        assertThrows(IllegalArgumentException.class,()->store.legacyWorker(url+"/other"));
        java.nio.file.Files.writeString(workers.resolve("entries"),"../a="+url);
        assertThrows(IllegalArgumentException.class,()->store.legacyWorker(url));
    }
    private final String socket="/run/biz/browser.sock";
    private final String routes="https://one.example=one,https://two.example:8443=two";

    @Test void exactOriginChoosesAnIsolatedWorker() {
        assertEquals(socket,BusinessBrowser.route(socket,"","https://one.example"));
        assertEquals(Path.of("/run/biz/one/browser.sock"),
            Path.of(BusinessBrowser.route(socket,routes,"https://ONE.example:443/login")));
        assertEquals(Path.of("/run/biz/two/browser.sock"),
            Path.of(BusinessBrowser.route(socket,routes,"https://two.example:8443/?t=one")));
    }

    @Test void unexpectedOriginsOrAmbiguousRoutesFailClosed() {
        for(String url:new String[]{"https://two.example","https://one.example.local","http://one.example",
            "https://someone@one.example","https://one.example:8443"})
            assertThrows(IllegalArgumentException.class,()->BusinessBrowser.route(socket,routes,url));
        for(String invalid:new String[]{"https://one.example=../one",routes+",https://one.example=other",
            routes+",https://three.example=one"})
            assertThrows(IllegalArgumentException.class,()->BusinessBrowser.route(socket,invalid,"https://one.example"));
    }
}
