// Sanitised script excerpts reconstructed from the chat text Ahmed sent
// about his ZTE ZXHN H168N V3.5 login page (2026-12-25) — إعادة تركيب من
// نص الشات، لا التقاط خام (not a raw capture; no secrets). Only the js-sha256 library markers are
// kept, not the whole library: its hex alphabet is lowercase, which is how
// the hash case is proven.
var n='0123456789abcdef';var JS_SHA256_NO_COMMON_JS=1;l.sha224=d(!0);
function webSubmitForm(){this.CreateNewSubmitForm=function(){var submitForm=document.createElement('FORM');
document.body.appendChild(submitForm);submitForm.method='POST';submitForm.action='';submitForm.id='flogin';return submitForm;};
this.createNewFormElement=function(elementName,elementValue){var newElement=document.createElement('INPUT');
newElement.setAttribute('name',elementName);newElement.setAttribute('value',elementValue);newElement.setAttribute('type','hidden');return newElement;};
this.addParameter=function(sName,sValue){var ele=this.createNewFormElement(sName,sValue);this.Form.appendChild(ele);};
this.Form=this.CreateNewSubmitForm();}
function g_loginToken(xml){var xmlObj=$(xml).text();var Password=$('#Frm_Password').val();
var SHA256Password=sha256(Password+xmlObj);var LoginFormObj=new webSubmitForm();
LoginFormObj.addParameter('Username',$('#Frm_Username').val());
LoginFormObj.addParameter('Password',SHA256Password);
LoginFormObj.addParameter('action','login');
LoginFormObj.Form.submit();}
var loadAllowAddr='/function_module/login_module/login_page/logintoken_lua.lua';
