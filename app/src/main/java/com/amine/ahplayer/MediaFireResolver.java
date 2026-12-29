package com.amine.ahplayer;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class MediaFireResolver {
    private static final int MAX_HOPS=6, CONNECT_TIMEOUT_MS=15000, READ_TIMEOUT_MS=30000, MAX_HTML_BYTES=2*1024*1024;
    private static final String USER_AGENT="Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";
    static String resolve(String input)throws Exception{
        String current=input==null?"":input.trim();if(current.startsWith("//"))current="https:"+current;
        Set<String> seen=new HashSet<>();Map<String,Map<String,String>> jars=new HashMap<>();
        for(int hop=0;hop<MAX_HOPS;hop++){
            URI uri=safeUri(current);String host=uri.getHost().toLowerCase(Locale.ROOT);
            if(MediaFireExtractor.isDirect(uri))return uri.toString();
            if(!MediaFireExtractor.isPageHost(host))throw new IllegalArgumentException("MediaFire returned an untrusted host: "+host);
            if(!seen.add(current))throw new IllegalStateException("MediaFire redirect loop detected");
            Reply reply=new HttpFetcher().get(current,cookieHeader(jars.get(host)));remember(jars,host,reply.cookies);
            String next;
            if(reply.status>=300&&reply.status<400&&reply.status!=304){
                if(reply.location==null||reply.location.isEmpty())throw new IllegalStateException("MediaFire redirect has no location");
                next=URI.create(current).resolve(reply.location).toString();
            }else{
                if(reply.status==403||reply.status==503)throw new IllegalStateException("MediaFire protection challenge or request rejection (HTTP "+reply.status+")");
                if(reply.status<200||reply.status>=300)throw new IllegalStateException("MediaFire page request failed (HTTP "+reply.status+")");
                MediaFireExtractor.Step step=MediaFireExtractor.next(reply.body,current);
                if(step==null)throw new IllegalStateException("MediaFire download link was not found in the page");
                next=step.url;
            }
            URI target=safeUri(next);String targetHost=target.getHost().toLowerCase(Locale.ROOT);
            if(!MediaFireExtractor.isPageHost(targetHost)&&!MediaFireExtractor.isDirect(target))throw new IllegalArgumentException("MediaFire redirected to an untrusted host");
            current=next;
        }
        throw new IllegalStateException("MediaFire exceeded the redirect limit");
    }
    private static URI safeUri(String value){URI u=URI.create(value);if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null||u.getUserInfo()!=null)throw new IllegalArgumentException("Invalid MediaFire HTTPS URL");return u;}
    private static void remember(Map<String,Map<String,String>> jars,String host,List<String> cookies){
        if(cookies==null)return;Map<String,String> jar=jars.computeIfAbsent(host,k->new HashMap<>());
        for(String line:cookies){String pair=line.split(";",2)[0];int eq=pair.indexOf('=');if(eq<1)continue;String name=pair.substring(0,eq).trim(),value=pair.substring(eq+1).trim();if(value.isEmpty())jar.remove(name);else jar.put(name,value);}
    }
    private static String cookieHeader(Map<String,String> jar){if(jar==null||jar.isEmpty())return null;StringBuilder b=new StringBuilder();for(Map.Entry<String,String>e:jar.entrySet()){if(b.length()>0)b.append("; ");b.append(e.getKey()).append('=').append(e.getValue());}return b.toString();}
    private static final class Reply{final int status;final String location,body;final List<String>cookies;Reply(int s,String l,String b,List<String>c){status=s;location=l;body=b;cookies=c;}}
    private static final class HttpFetcher{
        Reply get(String url,String cookie)throws Exception{
            HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();
            try{c.setInstanceFollowRedirects(false);c.setRequestMethod("GET");c.setConnectTimeout(CONNECT_TIMEOUT_MS);c.setReadTimeout(READ_TIMEOUT_MS);c.setRequestProperty("User-Agent",USER_AGENT);c.setRequestProperty("Accept-Language","ar,en-US;q=0.9,en;q=0.8");c.setRequestProperty("Accept","text/html");if(cookie!=null&&!cookie.isEmpty())c.setRequestProperty("Cookie",cookie);int status=c.getResponseCode();String body="";
                if(status>=200&&status<300)try(InputStream in=c.getInputStream()){body=readLimited(in);}
                return new Reply(status,c.getHeaderField("Location"),body,c.getHeaderFields().get("Set-Cookie"));
            }finally{c.disconnect();}
        }
        private static String readLimited(InputStream in)throws Exception{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[]buf=new byte[8192];int n;while((n=in.read(buf))>=0){if(out.size()+n>MAX_HTML_BYTES)throw new IllegalStateException("MediaFire page exceeds size limit");out.write(buf,0,n);}return out.toString(StandardCharsets.UTF_8.name());}
    }
    private MediaFireResolver(){}
}
