package com.ecency.core.app

/**
 * A synthetic dApp page for debug runs and screenshots (never in a release build): the platforms load [HTML] as if
 * it came from [URL], so the bridge serves it like any https page. It asks for a vote when it loads and has buttons
 * for a transfer, a sign-in signature and four votes in one request, a sign link and a button that opens that link six
 * seconds later (the iPhone app then asks whether to open it), a file button and one that asks with the browser's own
 * boxes. Nothing it asks for reaches the chain in a fake-data run.
 */
object DemoDapp {
    const val URL = "https://dapp.example/"

    val HTML = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Demo dApp</title><style>body{font-family:sans-serif;padding:24px}button{display:block;margin:12px 0;padding:12px;font-size:16px}</style></head>
<body><h2>Demo dApp</h2><p id="status">Asking for a vote...</p>
<button id="transfer" onclick="transfer()">Send 1 HIVE</button>
<button id="login" onclick="login()">Sign in with Keychain</button>
<button id="padded" onclick="padded()">Padded custom json</button>
<button id="several" onclick="several()">Four votes</button>
<p><a id="link" href="hive://sign/op/WyJ2b3RlIix7InZvdGVyIjoiX19zaWduZXIiLCJhdXRob3IiOiJzcGlrZS1hdXRob3IiLCJwZXJtbGluayI6Im5hdGl2ZS1nb2xkZW4tcG9zdCIsIndlaWdodCI6MTAwMDB9XQ..">Vote link</a></p>
<button id="later" onclick="later()">Vote link in 6 seconds</button>
<button id="ask" onclick="ask()">Message and questions</button>
<p><input id="file" type="file" accept="image/*,.pdf" onchange="show(this.files.length ? this.files[0].name : 'no file')"></p>
<script>
function show(r){document.getElementById('status').textContent=JSON.stringify(r);}
function transfer(){window.hive_keychain.requestTransfer('','spike-bob','1','Thanks','HIVE',show);}
function login(){window.hive_keychain.requestSignBuffer('','demo-login','Posting',show);}
function padded(){window.hive_keychain.requestCustomJson('','ssc-mainnet-hive','Active',' '.repeat(2001)+'{"note":"'+'x'.repeat(1500)+'","to":"spike-mallory","quantity":"1000"}','Swap',show);}
function several(){window.hive_keychain.requestBroadcast('spike-alice',['one','two','three','four'].map(function(p){return ['vote',{voter:'spike-alice',author:'spike-author',permlink:p,weight:10000}];}),'Posting',show);}
function ask(){alert('Your list is saved.');if(confirm('Delete the old list?'))show(prompt('Name of the new list','My list'));}
function later(){setTimeout(function(){document.getElementById('link').click();},6000);}
setTimeout(function(){ if (window.hive_keychain) window.hive_keychain.requestVote('','native-golden-post','spike-author',10000,show); else show('no bridge'); }, 600);
</script></body></html>"""
}
