package lt.features;

import lt.Config;
import lt.Engine;
import lt.Json;
import lt.net.SecureChannel;

import java.net.ServerSocket;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/** Real encrypted two-engine sync: root registration, pull, push, two-way, conflict and deletion. */
public final class SyncEndToEndRegression {
    public static void main(String[] args) throws Exception {
        Path temp=Files.createTempDirectory("kitsunelink-sync-e2e");
        Path homeA=temp.resolve("a-home"),homeB=temp.resolve("b-home"),local=temp.resolve("local"),remote=temp.resolve("remote");
        Files.createDirectories(local.resolve("empty-local"));Files.createDirectories(remote.resolve("empty-remote"));
        Files.writeString(remote.resolve("remote-only.txt"),"from remote\n");
        Files.writeString(local.resolve("local-only.txt"),"from local\n");
        Files.writeString(local.resolve("shared.txt"),"same initial\n");
        Files.writeString(remote.resolve("shared.txt"),"same initial\n");
        Files.writeString(local.resolve("ignored.tmp"),"excluded local file");
        byte[] resumePayload=new byte[2*1024*1024+19];new java.util.Random(81).nextBytes(resumePayload);Files.write(local.resolve("resume.bin"),resumePayload);
        Path outside=temp.resolve("outside-secret.txt");Files.writeString(outside,"must not be synchronised");try{Files.createSymbolicLink(local.resolve("linked-secret.txt"),outside);}catch(UnsupportedOperationException|IOException ignored){}
        Config a=new Config(homeA),b=new Config(homeB);
        int ap=port(),bp=port();
        a.setPeerCode(b.deviceId(),b.code());a.rememberPeer(b.deviceId(),b.deviceName(),"127.0.0.1",bp,false);
        b.setPeerCode(a.deviceId(),a.code());b.rememberPeer(a.deviceId(),a.deviceName(),"127.0.0.1",ap,false);
        b.updatePeerPermissions(a.deviceId(),true,true,true,true);
        Engine ea=new Engine(a,ap,port(),port(),Map.of()),eb=new Engine(b,bp,port(),port(),Map.of());
        String[] savedIds={null,null};
        try {
            ea.start(List.of(new SyncFeature()));eb.start(List.of(new SyncFeature()));
            Map<String,Object> quality=call(ea,"POST /api/diagnostics/peer-quality",Json.map("peerId",b.deviceId(),"samples",3));
            if(!Json.bool(quality,"ok",false)||Json.num(quality,"attempted",0)!=3||Json.num(quality,"succeeded",0)!=3)
                throw new AssertionError("authenticated peer-quality probes failed: "+quality);
            @SuppressWarnings("unchecked") Map<String,Object> rtt=(Map<String,Object>)quality.get("roundTripMillis");
            if(rtt==null||Json.num(rtt,"samples",0)!=3||Json.num(rtt,"min",-1)<0||!quality.containsKey("handshakeMillis"))
                throw new AssertionError("peer-quality metrics were incomplete: "+quality);
            try { call(ea,"POST /api/diagnostics/peer-quality",Json.map("peerId",b.deviceId(),"samples",11)); throw new AssertionError("peer-quality accepted excessive samples"); }
            catch(Engine.ApiError expected) { if(expected.status!=400) throw expected; }
            String rootId=addRoot(eb,remote);savedIds[0]=rootId;
            // Exercise paged manifests with more than one response page.
            for(int i=0;i<1005;i++)Files.write(remote.resolve(String.format(java.util.Locale.ROOT,"page-%04d.bin",i)),new byte[0]);
            try(SecureChannel ch=ea.open(b.deviceId())){
                ch.sendJson(Json.map("op","sync.manifest","rootId",rootId,"scanToken","page-check","offset",0,"limit",1000));
                Map<String,Object> first=ch.recvJson();
                if(!Json.bool(first,"hasMore",false)||Json.list(first,"entries").size()!=1000)throw new AssertionError("manifest first page was incorrect");
            }
            try(SecureChannel ch=ea.open(b.deviceId())){
                ch.sendJson(Json.map("op","sync.manifest","rootId",rootId,"scanToken","page-check","offset",1000,"limit",1000));
                Map<String,Object> second=ch.recvJson();
                if(Json.bool(second,"hasMore",true)||Json.list(second,"entries").size()!=8)throw new AssertionError("manifest second page was incorrect: "+second);
            }
            try(var paths=Files.list(remote)){for(Path f:paths.filter(x->x.getFileName().toString().startsWith("page-")).toList())Files.delete(f);}
            // Remote write and mkdir operations must reject traversal outside the registered root.
            try(SecureChannel ch=ea.open(b.deviceId())){
                ch.sendJson(Json.map("op","sync.write","rootId",rootId,"path","../escaped.txt","size",0,"sha256",java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(new byte[0]))));
                Map<String,Object> rejected=ch.recvJson();if(Json.bool(rejected,"ok",true))throw new AssertionError("sync write accepted a traversal path");
            }
            try(SecureChannel ch=ea.open(b.deviceId())){
                ch.sendJson(Json.map("op","sync.mkdir","rootId",rootId,"path","../escaped-dir"));
                Map<String,Object> rejected=ch.recvJson();if(Json.bool(rejected,"ok",true))throw new AssertionError("sync mkdir accepted a traversal path");
            }
            // Interrupt an upload after 512 KiB. The subsequent job must continue from the staged offset.
            try(SecureChannel ch=ea.open(b.deviceId())){
                ch.sendJson(Json.map("op","sync.write","rootId",rootId,"path","resume.bin","size",resumePayload.length,"sha256",java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(resumePayload))));
                Map<String,Object> ready=ch.recvJson();if(!Json.bool(ready,"ok",false))throw new AssertionError("remote rejected interrupted upload setup: "+ready);
                ch.send(SecureChannel.T_DATA,resumePayload,0,512*1024);
            }
            Path partial=remote.resolve("resume.bin.kitsunelink-sync-part");
            long partialDeadline=System.currentTimeMillis()+5000;while(System.currentTimeMillis()<partialDeadline&&(!Files.exists(partial)||Files.size(partial)<512*1024))Thread.sleep(25);
            if(!Files.isRegularFile(partial)||Files.size(partial)!=512*1024)throw new AssertionError("interrupted sync upload did not retain partial data");
            Map<String,Object> roots=call(ea,"POST /api/sync/remote-roots",Json.map("peerId",b.deviceId()));
            @SuppressWarnings("unchecked") List<Map<String,Object>> rs=(List<Map<String,Object>>)roots.get("roots");
            if(rs==null||rs.stream().noneMatch(x->rootId.equals(x.get("id"))))throw new AssertionError("remote root discovery failed");
            Map<String,Object> created=call(ea,"POST /api/sync/jobs/create",Json.map("peerId",b.deviceId(),"remoteRootId",rootId,"remoteRootName","Remote","localRoot",local.toString(),"mode","two-way","intervalSeconds",3600));
            String id=String.valueOf(created.get("id"));savedIds[1]=id;
            await(ea,id,"Completed");
            if(!Files.readString(local.resolve("remote-only.txt")).equals("from remote\n"))throw new AssertionError("remote file was not pulled");
            if(!Files.isDirectory(local.resolve("empty-remote"))||!Files.isDirectory(remote.resolve("empty-local")))throw new AssertionError("empty directories were not synchronised");
            if(!Files.readString(remote.resolve("local-only.txt")).equals("from local\n"))throw new AssertionError("local file was not pushed");
            if(!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(resumePayload),MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(remote.resolve("resume.bin")))))throw new AssertionError("interrupted upload did not resume with intact content");
            if(!Files.exists(local.resolve("ignored.tmp"))||Files.exists(remote.resolve("ignored.tmp")))throw new AssertionError("default exclusion pattern was not respected");
            // Change one side after baseline: one-way delta should propagate.
            Files.writeString(local.resolve("local-only.txt"),"local updated\n");
            awaitContent(remote.resolve("local-only.txt"),"local updated\n",15_000);
            if(!Files.readString(remote.resolve("local-only.txt")).equals("local updated\n"))throw new AssertionError("local update was not pushed");
            // Simultaneous edits must preserve both versions as conflict copies.
            Files.writeString(local.resolve("shared.txt"),"local conflict\n");
            Files.writeString(remote.resolve("shared.txt"),"remote conflict\n");
            run(ea,id);await(ea,id,"Completed with conflicts");
            try(var ls=Files.list(local)){if(ls.noneMatch(p->p.getFileName().toString().contains("conflict-remote")))throw new AssertionError("remote conflict copy missing locally");}
            try(var ls=Files.list(remote)){if(ls.noneMatch(p->p.getFileName().toString().contains("conflict-local")))throw new AssertionError("local conflict copy missing remotely");}
            // Deletion is opt-in and permission-gated. Delete a synced file locally.
            Files.delete(local.resolve("remote-only.txt"));
            call(ea,"POST /api/sync/jobs/update",Json.map("id",id,"propagateDeletes",true));
            b.updatePeerPermissions(a.deviceId(),true,true,true,false);
            run(ea,id);await(ea,id,"Failed");
            if(!Files.exists(remote.resolve("remote-only.txt")))throw new AssertionError("deletion bypassed remote permission gate");
            b.updatePeerPermissions(a.deviceId(),true,true,true,true);
            run(ea,id);await(ea,id,"Completed");
            if(Files.exists(remote.resolve("remote-only.txt")))throw new AssertionError("enabled deletion did not propagate");
            Files.delete(local.resolve("empty-local"));run(ea,id);await(ea,id,"Completed");if(Files.exists(remote.resolve("empty-local")))throw new AssertionError("empty-directory deletion did not propagate");
            // Verify transferred content using SHA-256, not timestamps.
            if(!sha(local.resolve("local-only.txt")).equals(sha(remote.resolve("local-only.txt"))))throw new AssertionError("post-sync content hashes differ");
            call(ea,"POST /api/sync/jobs/pause",Json.map("id",id));
            if(!"Paused".equals(findJob(ea,id).get("status")))throw new AssertionError("pause state was not exposed");
            call(ea,"POST /api/sync/jobs/resume",Json.map("id",id));await(ea,id,"Completed");
            // Pull-only must not send local-only files; push-only must not pull remote-only files.
            Path pullLocal=temp.resolve("pull-only-local");Files.createDirectories(pullLocal);Files.writeString(pullLocal.resolve("pull-local-sentinel.txt"),"do not push");Files.writeString(remote.resolve("pull-source.txt"),"remote pull source");
            Map<String,Object> pullJob=call(ea,"POST /api/sync/jobs/create",Json.map("peerId",b.deviceId(),"remoteRootId",rootId,"remoteRootName","Remote","localRoot",pullLocal.toString(),"mode","pull","intervalSeconds",3600));
            String pullId=String.valueOf(pullJob.get("id"));await(ea,pullId,"Completed");
            if(!Files.exists(pullLocal.resolve("pull-source.txt"))||Files.exists(remote.resolve("pull-local-sentinel.txt")))throw new AssertionError("pull-only direction failed");
            Path pushLocal=temp.resolve("push-only-local");Files.createDirectories(pushLocal);Files.writeString(pushLocal.resolve("push-source.txt"),"local push source");Files.writeString(remote.resolve("remote-only-for-push.txt"),"do not pull");
            Map<String,Object> pushJob=call(ea,"POST /api/sync/jobs/create",Json.map("peerId",b.deviceId(),"remoteRootId",rootId,"remoteRootName","Remote","localRoot",pushLocal.toString(),"mode","push","intervalSeconds",3600));
            String pushId=String.valueOf(pushJob.get("id"));await(ea,pushId,"Completed");
            if(!Files.exists(remote.resolve("push-source.txt"))||Files.exists(pushLocal.resolve("remote-only-for-push.txt")))throw new AssertionError("push-only direction failed");
            if(Files.exists(remote.resolve("linked-secret.txt")))throw new AssertionError("symbolic link was synchronised");
            if(Files.exists(temp.resolve("escaped.txt"))||Files.exists(temp.resolve("escaped-dir")))throw new AssertionError("sync path escaped registered root");
            System.out.println("Authenticated peer-quality probes passed; encrypted two-engine sync passed: paged manifests, interrupted upload recovery, pull, push, delta, conflict copies, deletion permission gate, pause/resume and SHA-256 verification");
        } finally {ea.stop();eb.stop();}
        // Both root registrations and job baselines must survive process restarts.
        Engine restartedA=new Engine(new Config(homeA),0,0,0,Map.of());
        Engine restartedB=new Engine(new Config(homeB),0,0,0,Map.of());
        try {
            restartedA.start(List.of(new SyncFeature()));restartedB.start(List.of(new SyncFeature()));
            @SuppressWarnings("unchecked") List<Map<String,Object>> savedJobs=(List<Map<String,Object>>)restartedA.state().get("syncJobs");
            if(savedJobs.stream().noneMatch(j->savedIds[1].equals(j.get("id"))&&j.get("baseline") instanceof Map<?,?> bmap&&!bmap.isEmpty()))throw new AssertionError("sync job baseline did not survive restart");
            @SuppressWarnings("unchecked") List<Map<String,Object>> savedRoots=(List<Map<String,Object>>)restartedB.state().get("syncRoots");
            if(savedRoots.stream().noneMatch(r->savedIds[0].equals(r.get("id"))))throw new AssertionError("registered sync root did not survive restart");
            System.out.println("Sync roots, jobs and content baselines survived engine restart");
        } finally {restartedA.stop();restartedB.stop();}
    }
    private static String addRoot(Engine e,Path p)throws Exception{Map<String,Object>m=call(e,"POST /api/sync/roots/add",Json.map("path",p.toString(),"name","Remote test root"));return String.valueOf(m.get("id"));}
    private static Map<String,Object> call(Engine e,String route,Map<String,Object> body)throws Exception{Engine.Req r=new Engine.Req();r.method="POST";r.path=route.substring(route.indexOf(' ')+1);r.body=body;@SuppressWarnings("unchecked")Map<String,Object>m=(Map<String,Object>)e.routes.get(route).handle(r);return m;}
    private static void run(Engine e,String id)throws Exception{call(e,"POST /api/sync/jobs/run",Json.map("id",id));}
    private static Map<String,Object> findJob(Engine e,String id){@SuppressWarnings("unchecked")List<Map<String,Object>>jobs=(List<Map<String,Object>>)e.state().get("syncJobs");return jobs.stream().filter(j->id.equals(j.get("id"))).findFirst().orElse(Map.of());}
    private static void await(Engine e,String id,String expected)throws Exception{long end=System.currentTimeMillis()+30_000;while(System.currentTimeMillis()<end){@SuppressWarnings("unchecked")List<Map<String,Object>>jobs=(List<Map<String,Object>>)e.state().get("syncJobs");for(Map<String,Object>j:jobs)if(id.equals(j.get("id"))&&expected.equals(j.get("status"))&&!Boolean.TRUE.equals(j.get("running")))return;for(Map<String,Object>j:jobs)if(id.equals(j.get("id"))&&"Failed".equals(j.get("status"))&&!"Failed".equals(expected))throw new AssertionError("sync failed: "+j.get("error"));Thread.sleep(50);}throw new AssertionError("sync did not reach "+expected+": "+e.state().get("syncJobs"));}
    private static void awaitContent(Path p,String expected,long timeout)throws Exception{long end=System.currentTimeMillis()+timeout;while(System.currentTimeMillis()<end){if(Files.isRegularFile(p)&&Files.readString(p).equals(expected))return;Thread.sleep(50);}throw new AssertionError("watcher did not propagate local change to "+p);}
    private static String sha(Path p)throws Exception{return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));}
    private static int port()throws Exception{try(ServerSocket s=new ServerSocket(0)){return s.getLocalPort();}}
}
