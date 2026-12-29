package com.amine.ahplayer;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MediaFireExtractor {
    static final Pattern DOWNLOAD_HOST = Pattern.compile("download[0-9]*\\.mediafire\\.com", Pattern.CASE_INSENSITIVE);
    static final class Step { final String url; final boolean direct; Step(String url, boolean direct) { this.url=url; this.direct=direct; } }
    private static final Pattern ANCHOR = Pattern.compile("<a\\b([^>]*)>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ATTRIBUTE = Pattern.compile("([a-zA-Z_:][-a-zA-Z0-9_:.]*)\\s*(?:=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+)))?", Pattern.DOTALL);
    private static final Pattern SCRAMBLED = Pattern.compile("data-scrambled-url\\s*=\\s*([\"'])(.*?)\\1", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ANY_DATA_ATTRIBUTE = Pattern.compile("\\bdata-[\\w:-]+\\s*=\\s*([\"'])(.*?)\\1", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SERIALIZED_DIRECT = Pattern.compile("(?:https?:)?//download[0-9]*\\.mediafire\\.com/[^\\s\"'<>\\\\]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern ENCODED_DIRECT = Pattern.compile("https?(?::|%3A)(?:/|%2F){2}download[0-9]*(?:\\.|%2E)mediafire(?:\\.|%2E)com(?:/|%2F)[^\\s\"'<>\\\\]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(?:x([0-9a-fA-F]+)|([0-9]+));");

    static Step next(String html, String pageUrl) {
        if (html == null) return null;
        List<Map<String,String>> anchors = anchors(html);
        String buttonHref = null;
        for (Map<String,String> a : anchors) {
            String href=a.get("href");
            if (href != null && !href.trim().isEmpty() &&
                ("downloadButton".equals(a.get("id")) || "download file".equalsIgnoreCase(String.valueOf(a.get("aria-label")).trim()))) { buttonHref=href; break; }
        }
        List<String> candidates = new ArrayList<>();
        if (buttonHref != null) candidates.add(buttonHref);
        Matcher scrambled=SCRAMBLED.matcher(html);
        while(scrambled.find()) candidates.add(decodeBase64(decodeEntities(scrambled.group(2))));
        for(Map<String,String> a:anchors) if(a.get("href")!=null)candidates.add(a.get("href"));
        String flattened=html.replace("\\\\/", "/").replaceAll("(?i)\\\\u002f", "/").replaceAll("(?i)\\\\x2f", "/");
        Matcher serialized=SERIALIZED_DIRECT.matcher(flattened);
        while(serialized.find()) candidates.add(serialized.group());
        Matcher encoded=ENCODED_DIRECT.matcher(html);
        while(encoded.find()) try { candidates.add(URLDecoder.decode(encoded.group(),"UTF-8")); } catch(Exception ignored) {}
        Matcher data=ANY_DATA_ATTRIBUTE.matcher(html);
        while(data.find()){String v=decodeEntities(data.group(2)).trim();if(!v.isEmpty()){candidates.add(v);candidates.add(decodeBase64(v));}}
        for(String raw:candidates){URI u=absolute(raw,pageUrl);if(u!=null&&isDirect(u))return new Step(u.toString(),true);}
        if(buttonHref!=null){URI u=absolute(buttonHref,pageUrl);if(u!=null&&isPageHost(u.getHost()))return new Step(u.toString(),false);}
        return null;
    }
    static boolean isDirect(URI u){return u.getHost()!=null&&DOWNLOAD_HOST.matcher(u.getHost()).matches()&&u.getRawPath()!=null&&u.getRawPath().length()>1;}
    static boolean isPageHost(String h){if(h==null)return false;String s=h.toLowerCase(Locale.ROOT);return s.equals("mediafire.com")||s.equals("www.mediafire.com")||s.equals("m.mediafire.com");}
    private static List<Map<String,String>> anchors(String html){
        List<Map<String,String>> out=new ArrayList<>();Matcher tag=ANCHOR.matcher(html);
        while(tag.find()){Map<String,String>a=new HashMap<>();Matcher m=ATTRIBUTE.matcher(tag.group(1));while(m.find()){String v=m.group(2)!=null?m.group(2):m.group(3)!=null?m.group(3):m.group(4)!=null?m.group(4):"";a.putIfAbsent(m.group(1).toLowerCase(Locale.ROOT),decodeEntities(v));}out.add(a);}return out;
    }
    private static URI absolute(String raw,String page){
        if(raw==null)return null;String v=decodeEntities(raw.trim());if(v.isEmpty()||v.startsWith("#")||v.toLowerCase(Locale.ROOT).startsWith("javascript:"))return null;
        try{if(v.startsWith("//"))v="https:"+v;URI u=URI.create(page).resolve(v);if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null||u.getUserInfo()!=null)return null;return u;}catch(Exception e){return null;}
    }
    private static String decodeBase64(String v){String s=v==null?"":v.trim();if(s.length()<8||!s.matches("[A-Za-z0-9+/_=-]+"))return "";try{s=s.replace('-','+').replace('_','/');while(s.length()%4!=0)s+="=";return new String(Base64.getDecoder().decode(s),StandardCharsets.UTF_8);}catch(Exception e){return "";}}
    static String decodeEntities(String v){
        String out=v.replace("&amp;","&").replace("&quot;","\"").replace("&apos;","'").replace("&lt;","<").replace("&gt;",">").replace("&sol;","/").replace("&colon;",":").replace("&period;",".");
        Matcher m=NUMERIC_ENTITY.matcher(out);StringBuffer b=new StringBuffer();while(m.find()){int c=m.group(1)!=null?Integer.parseInt(m.group(1),16):Integer.parseInt(m.group(2));m.appendReplacement(b,Matcher.quoteReplacement(new String(Character.toChars(c))));}m.appendTail(b);return b.toString().replace("&amp;","&");
    }
    private MediaFireExtractor(){}
}
