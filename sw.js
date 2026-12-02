// Network first for the page and data, so updates show straight away; cache as a fallback for offline use.
const C='mileposts-v4',SHARE='mileposts-shared';
self.addEventListener('install',e=>{self.skipWaiting();e.waitUntil(caches.open(C).then(c=>c.addAll(['./','index.html','upload.html','mileposts.json','manifest.webmanifest','icon-192.png'])))});
self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));
self.addEventListener('fetch',e=>{
  const u=new URL(e.request.url);
  // Photos shared to the app from Google Photos or Gallery (Android Share menu) arrive here as a form post.
  // Keep them in a cache and open the upload page, which picks them up.
  if(e.request.method==='POST'&&u.origin===location.origin&&u.pathname.endsWith('/share-target')){
    e.respondWith((async()=>{
      try{
        const fd=await e.request.formData(),c=await caches.open(SHARE),t=Date.now();
        let i=0;
        for(const f of fd.getAll('photos')){
          if(!(f instanceof File))continue;
          await c.put(new Request(`./shared/${t}-${i++}`),new Response(f,{headers:{
            'content-type':f.type||'application/octet-stream','x-name':encodeURIComponent(f.name||'photo.jpg'),'x-modified':String(f.lastModified||t)}}));
        }
      }catch(err){}
      return Response.redirect('./upload.html?shared=1',303);
    })());
    return;
  }
  if(e.request.method!=='GET'||u.origin!==location.origin||u.pathname.includes('/__app/'))return;  // __app: photos served by the Android app
  // always ask GitHub for the latest copy (revalidate), so new photos show straight away
  // pages too: a navigation can't be copied with a new cache setting, so fetch its address afresh
  const req=e.request.mode==='navigate'?new Request(u.href,{cache:'no-cache',credentials:'same-origin'}):new Request(e.request,{cache:'no-cache'});
  e.respondWith(fetch(req).then(r=>{const k=r.clone();caches.open(C).then(c=>c.put(e.request,k));return r}).catch(()=>caches.match(e.request)));
});
