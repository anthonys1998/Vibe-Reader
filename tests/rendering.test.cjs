const {chromium}=require('playwright');
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const source=fs.readFileSync(path.join(__dirname,'../app/src/main/java/com/paperlight/reader/ui/reader/EpubReaderScreen.kt'),'utf8');
let script=source.split('): String = """')[1].split('""".trimIndent()')[0].replace(/\$\{when \(themeMode\)[\s\S]*?\}\}/g,"'white'").replaceAll("${'$'}",'$');
for(const [k,v] of Object.entries({fontScale:1,scrollMode:false,widthPx:360,heightPx:720,flip:true,reduceMotion:false,eInkMode:false,chapterIndex:2,initialFraction:0,lastChapterIndex:8,entryDirection:0}))script=script.replaceAll('${'+k+'}',String(v)).replaceAll('$'+k,String(v));
(async()=>{
 const browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH,headless:true,args:['--no-sandbox']});
 const page=await browser.newPage({viewport:{width:360,height:720},hasTouch:true,isMobile:true});
 const errors=[];page.on('pageerror',e=>errors.push(e.message));
 await page.setContent('<meta name="viewport" content="width=device-width,initial-scale=1"><h1>Chapter One</h1>'+Array.from({length:60},(_,i)=>`<p>Paragraph ${i+1}. The evening light fell across the quiet library. Each page should follow your hand, revealing the words underneath.</p>`).join(''));
 await page.evaluate(()=>{window.reports=[];window.Paperlight={onPage:(...x)=>reports.push(x),onReaderTap(){},onChapterTurn(){},onSelection(){}};});
 await page.evaluate(script);
 await page.waitForTimeout(200);
 assert.deepEqual(await page.evaluate(()=>{
   const style=getComputedStyle(document.getElementById('paperlight-content'));
   return [style.marginTop,style.marginLeft,style.marginBottom];
 }),['56px','24px','24px']);
 const cdp=await page.context().newCDPSession(page);
 async function touch(type,x){await cdp.send('Input.dispatchTouchEvent',{type,touchPoints:type==='touchEnd'||type==='touchCancel'?[]:[{x,y:370}]});}
 await touch('touchStart',300);await touch('touchMove',120);
 await page.waitForTimeout(40);
 const forward=await page.evaluate(()=>({clip:document.getElementById('paperlight-viewport').style.clipPath,layers:document.querySelectorAll('body > div').length}));
 assert.match(forward.clip,/polygon/);assert.equal(forward.layers,4);
 await page.screenshot({path:path.join(__dirname,'curl-forward.png')});
 await touch('touchEnd');await page.waitForTimeout(400);
 assert.equal(await page.evaluate(()=>reports.at(-1)[0]),1);
 await touch('touchStart',60);await touch('touchMove',240);await page.waitForTimeout(40);
 assert.equal(await page.evaluate(()=>document.getElementById('paperlight-viewport').style.clipPath),forward.clip,'backward halfway must exactly reverse forward halfway');
 await page.screenshot({path:path.join(__dirname,'curl-back.png')});
 await touch('touchEnd');await page.waitForTimeout(400);
 assert.equal(await page.evaluate(()=>reports.at(-1)[0]),0);
 await page.evaluate(()=>paperlightSetFlip(false));
 await touch('touchStart',300);await touch('touchMove',210);
 assert.equal(await page.evaluate(()=>document.getElementById('paperlight-viewport').scrollLeft),90);
 await touch('touchMove',140);
 assert.equal(await page.evaluate(()=>document.getElementById('paperlight-viewport').scrollLeft),160);
 await touch('touchCancel');
 assert.equal(await page.evaluate(()=>document.getElementById('paperlight-viewport').scrollLeft),0);
 for(const texture of ['grain','linen','none']){
   await page.evaluate(texture=>paperlightSetAppearance({size:1,lineHeight:1.65,margins:24,font:'serif',alignment:'original',texture}),texture);
   const bg=await page.evaluate(()=>getComputedStyle(document.getElementById('paperlight-viewport')).backgroundImage);
   assert.equal(bg==='none',texture==='none');
 }
 await page.evaluate(()=>paperlightTheme('dark'));
 assert.equal(await page.evaluate(()=>getComputedStyle(document.getElementById('paperlight-viewport')).backgroundColor),'rgb(29, 32, 31)');
 assert.deepEqual(errors,[]);
 // Fixed-layout image-only pages fill the viewport without stretching, margins, or texture.
 const image='data:image/svg+xml,'+encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="400" height="800"><rect width="400" height="800" fill="red"/></svg>');
 async function imagePage(fixed,src=image){
   await page.setContent(`<html style="margin:0;padding:0;width:612px;height:792px"><head><meta name="viewport" content="width=device-width,initial-scale=1">${fixed?'<meta name="paperlight-pre-paginated" content="true">':''}</head><body class="pdf-original-page" style="margin:0;padding:0;width:612px;height:792px;overflow:hidden"><span id="pdf-page-1"></span><img src="${src}" alt="PDF page 1" style="display:block;width:100%;height:100%;object-fit:contain"></body></html>`);
   await page.evaluate(()=>{window.Paperlight={onPage(){},onReaderTap(){},onChapterTurn(){},onSelection(){}};window.paperlightInitialAppearance={size:1,lineHeight:1.65,margins:24,font:'serif',alignment:'original',texture:'linen'};});
   await page.evaluate(script);
   await page.waitForTimeout(100);
 }
 async function dimensions(){return page.evaluate(()=>{const c=document.getElementById('paperlight-content'),i=c.querySelector('img'),v=document.getElementById('paperlight-viewport');return {content:[c.offsetWidth,c.offsetHeight],image:[i.offsetWidth,i.offsetHeight],fit:getComputedStyle(i).objectFit,texture:getComputedStyle(v).backgroundImage,margin:getComputedStyle(c).marginLeft};});}
 await imagePage(true);
 assert.deepEqual(await dimensions(),{content:[360,720],image:[360,720],fit:'contain',texture:'none',margin:'0px'});
 await page.setViewportSize({width:720,height:360});await page.waitForTimeout(150);
 assert.deepEqual((await dimensions()).content,[720,360]);
 await imagePage(false);
 assert.notEqual((await dimensions()).margin,'0px');
 await imagePage(true,'missing-page.png');
 assert.equal(await page.locator('.paperlight-missing-image').count(),1);
 assert.deepEqual(errors,[]);
 // Hybrid pages retain image/text alignment through search, themes, typography, and resize.
 await page.setViewportSize({width:360,height:720});
 await page.setContent(`<html><head><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="paperlight-pre-paginated" content="true"></head><body><div class="pdf-hybrid-page" data-width="400" data-height="800" style="position:relative;width:400px;height:800px"><img src="${image}" style="width:100%;height:100%"><span style="position:absolute;left:10%;top:20%;width:20%;height:4%;font-size:24px;color:transparent">Hello</span> <span style="position:absolute;left:31%;top:20%;width:20%;height:4%;font-size:24px;color:transparent">world</span></div></body></html>`);
 await page.evaluate(()=>{window.Paperlight={onPage(){},onReaderTap(){},onChapterTurn(){},onSelection(){},onSearchMiss(){throw Error('search missed')}}});
 await page.evaluate(script);await page.waitForTimeout(100);
 async function hybridGeometry(){return page.evaluate(()=>{const w=document.querySelector('.pdf-hybrid-page').getBoundingClientRect(),i=document.querySelector('.pdf-hybrid-page img').getBoundingClientRect(),range=document.createRange();range.selectNodeContents(document.querySelector('.pdf-hybrid-page span'));const t=range.getBoundingClientRect();return {wrapper:[w.width,w.height],image:[i.width,i.height],relative:[(t.left-w.left)/w.width,(t.top-w.top)/w.height],color:getComputedStyle(document.querySelector('.pdf-hybrid-page span')).color};});}
 const before=await hybridGeometry();assert.deepEqual(before.wrapper,before.image);
 const bounds=await page.evaluate(()=>{const r=document.querySelector('.pdf-hybrid-page img').getBoundingClientRect();return {left:r.left,right:r.right,top:r.top,bottom:r.bottom};});
 assert.ok(bounds.left>=-1&&bounds.right<=361&&bounds.top>=-1&&bounds.bottom<=721, `portrait page must fit the 360×720 screen: ${JSON.stringify(bounds)}`);
 const fitted=await page.evaluate(()=>{const span=document.querySelector('.pdf-hybrid-page span'),range=document.createRange();range.selectNodeContents(span);const word=range.getBoundingClientRect(),page=span.closest('.pdf-hybrid-page').getBoundingClientRect();return {box:span.getBoundingClientRect().width,glyph:word.width,top:(word.top-page.top)/page.height,height:word.height/page.height,selection:getComputedStyle(span,'::selection').color,highlight:getComputedStyle(span,'::highlight(paperlight-search)').color,highlightBackground:getComputedStyle(span,'::highlight(paperlight-search)').backgroundColor};});
 assert.ok(Math.abs(fitted.box-fitted.glyph)<1, 'word glyphs fit their original box');
 assert.ok(Math.abs(fitted.top-.2)<.002&&Math.abs(fitted.height-.04)<.002, 'word glyphs fit the original vertical box');
 assert.equal(fitted.selection,'rgba(0, 0, 0, 0)');
 assert.equal(fitted.highlight,'rgba(0, 0, 0, 0)');
 assert.match(fitted.highlightBackground,/rgba\(.*0\.45\)/);assert.ok(Math.abs(before.relative[0]-.1)<.002&&Math.abs(before.relative[1]-.2)<.002);
 await page.evaluate(()=>paperlightFind('Hello world',0));
 assert.equal(await page.evaluate(()=>CSS.highlights.get('paperlight-search').size),1);
 const highlightRect=await page.evaluate(()=>{const r=[...CSS.highlights.get('paperlight-search')][0].getBoundingClientRect(),s=document.querySelector('.pdf-hybrid-page span').getBoundingClientRect();return [r.width,r.height,Math.abs(r.left-s.left),Math.abs(r.top-s.top)];});
 assert.ok(highlightRect[0]>0&&highlightRect[1]>0&&highlightRect[2]<2&&highlightRect[3]<30);
 await page.evaluate(()=>{paperlightTheme('dark');paperlightSetAppearance({size:1.5,lineHeight:2,margins:30,font:'sans-serif',alignment:'center',texture:'linen'});});
 assert.equal((await hybridGeometry()).color,'rgba(0, 0, 0, 0)');
 await page.setViewportSize({width:720,height:360});await page.waitForTimeout(150);
 const after=await hybridGeometry();assert.deepEqual(after.wrapper,after.image);assert.ok(Math.abs(after.relative[0]-.1)<.002&&Math.abs(after.relative[1]-.2)<.002);assert.ok(after.wrapper[1]<=360);
 assert.equal(await page.evaluate(()=>CSS.highlights.get('paperlight-search').size),1);
 await page.evaluate(()=>paperlightSetScroll(true));await page.waitForTimeout(100);
 assert.ok(await page.evaluate(()=>{const r=document.querySelector('.pdf-hybrid-page').getBoundingClientRect();return Math.abs((r.top+r.bottom)/2-innerHeight/2)<2;}));
 assert.deepEqual(errors,[]);
 // Positioned pages keep visible, selectable text at its original coordinates.
 await page.setViewportSize({width:360,height:720});
 await page.setContent(`<html><head><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="paperlight-pre-paginated" content="true"></head><body><div class="pdf-positioned-page" data-width="400" data-height="800" style="position:relative;width:400px;height:800px;background:white"><span class="pdf-positioned-word" style="position:absolute;left:40px;top:160px;font-size:24px;color:rgb(35, 68, 102)">Hello</span> <span class="pdf-positioned-word" style="position:absolute;left:124px;top:160px;font-size:24px;color:rgb(35, 68, 102)">world</span></div></body></html>`);
 await page.evaluate(()=>{window.Paperlight={onPage(){},onReaderTap(){},onChapterTurn(){},onSelection(){},onSearchMiss(){throw Error('search missed')}}});
 await page.evaluate(script);await page.waitForTimeout(100);
 async function positionedGeometry(){return page.evaluate(()=>{const p=document.querySelector('.pdf-positioned-page'),w=p.querySelector('span'),r=p.getBoundingClientRect(),b=w.getBoundingClientRect();return {size:[r.width,r.height],relative:[(b.left-r.left)/r.width,(b.top-r.top)/r.height],color:getComputedStyle(w).color,background:getComputedStyle(p).backgroundColor};});}
 const positionedBefore=await positionedGeometry();
 assert.ok(positionedBefore.size[0]<=360&&positionedBefore.size[1]<=720);
 assert.ok(Math.abs(positionedBefore.relative[0]-.1)<.002&&Math.abs(positionedBefore.relative[1]-.2)<.002);
 assert.equal(positionedBefore.color,'rgb(35, 68, 102)');assert.equal(positionedBefore.background,'rgb(255, 255, 255)');
 assert.equal(await page.evaluate(()=>{const r=document.createRange();r.selectNodeContents(document.querySelector('.pdf-positioned-word'));getSelection().removeAllRanges();getSelection().addRange(r);return getSelection().toString();}),'Hello');
 await page.evaluate(()=>{paperlightFind('Hello world',0);paperlightHighlights([[0,5,'yellow',null,false]]);paperlightTheme('dark');paperlightSetAppearance({size:1.5,lineHeight:2,margins:30,font:'sans-serif',alignment:'center',texture:'linen'});});
 assert.equal(await page.evaluate(()=>CSS.highlights.get('paperlight-search').size),1);
 assert.equal(await page.evaluate(()=>CSS.highlights.get('paperlight-note').size),1);
 const positionedDark=await positionedGeometry();
 assert.equal(positionedDark.color,positionedBefore.color);assert.equal(positionedDark.background,positionedBefore.background);
 assert.deepEqual(positionedDark.relative,positionedBefore.relative);
 await page.setViewportSize({width:720,height:360});await page.waitForTimeout(150);
 const positionedAfter=await positionedGeometry();
 assert.ok(positionedAfter.size[1]<=360&&Math.abs(positionedAfter.relative[0]-.1)<.002&&Math.abs(positionedAfter.relative[1]-.2)<.002);
 assert.deepEqual(errors,[]);
 await browser.close();console.log('PASS: Chromium reader interactions and fixed-layout image pages.');
})().catch(e=>{console.error(e);process.exit(1)});
