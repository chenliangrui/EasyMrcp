package com.cfsl.easymrcp.tcp.handler;

import com.alibaba.fastjson.JSONObject;
import com.cfsl.easymrcp.mrcp.MrcpManage;
import com.cfsl.easymrcp.tcp.MrcpEvent;
import com.cfsl.easymrcp.tcp.TcpClientNotifier;
import com.cfsl.easymrcp.tcp.TcpEventType;
import com.cfsl.easymrcp.tcp.TcpResponse;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class ClientConnectEventHandlerTests {

    @Test
    void clientConnectShouldSaveAsrEngineForCurrentCall() {
        MrcpManage mrcpManage = mock(MrcpManage.class);
        ClientConnectEventHandler handler = new ClientConnectEventHandler(mrcpManage);
        MrcpEvent event = new MrcpEvent("call-1", null, TcpEventType.ClientConnect,
                "{\"AsrEngine\":\"funasr\"}");

        handler.handleEvent(event, mock(TcpClientNotifier.class));

        verify(mrcpManage).updateConnection("call-1", null, "funasr", null, null);
    }

    @Test
    void clientConnectShouldSaveAsrOptionsForCurrentCall() {
        MrcpManage mrcpManage = mock(MrcpManage.class);
        ClientConnectEventHandler handler = new ClientConnectEventHandler(mrcpManage);
        // 平台按字符串下发AsrOptions，这里同时验证二次编码的解析
        MrcpEvent event = new MrcpEvent("call-1", null, TcpEventType.ClientConnect,
                "{\"AsrEngine\":\"volcengine\",\"AsrOptions\":\"{\\\"speakerDiarization\\\":true}\"}");

        handler.handleEvent(event, mock(TcpClientNotifier.class));

        JSONObject expectedOptions = JSONObject.parseObject("{\"speakerDiarization\":true}");
        verify(mrcpManage).updateConnection("call-1", null, "volcengine", null, expectedOptions);
    }

    @Test
    void clientConnectShouldSaveAsrPatternForCurrentCall() {
        MrcpManage mrcpManage = mock(MrcpManage.class);
        ClientConnectEventHandler handler = new ClientConnectEventHandler(mrcpManage);
        MrcpEvent event = new MrcpEvent("call-1", null, TcpEventType.ClientConnect,
                "{\"AsrEngine\":\"volcengine\",\"AsrPattern\":\" dictation \",\"AsrOptions\":\"{}\"}");

        handler.handleEvent(event, mock(TcpClientNotifier.class));

        verify(mrcpManage).updateConnection("call-1", null, "volcengine", "dictation", JSONObject.parseObject("{}"));
    }

    @Test
    void clientConnectShouldIgnoreUnknownAsrPatternAndKeepConfigDefault() {
        MrcpManage mrcpManage = mock(MrcpManage.class);
        ClientConnectEventHandler handler = new ClientConnectEventHandler(mrcpManage);
        MrcpEvent event = new MrcpEvent("call-1", null, TcpEventType.ClientConnect,
                "{\"AsrEngine\":\"volcengine\",\"AsrPattern\":\"translate\"}");

        handler.handleEvent(event, mock(TcpClientNotifier.class));

        verify(mrcpManage).updateConnection("call-1", null, "volcengine", null, null);
    }

    @Test
    void spyConnectWithoutAsrEngineShouldReturnErrorAndSkipConnectionSetup() {
        MrcpManage mrcpManage = mock(MrcpManage.class);
        ClientConnectEventHandler handler = new ClientConnectEventHandler(mrcpManage);
        MrcpEvent event = new MrcpEvent("call-1", null, TcpEventType.ClientConnect,
                "{\"Type\":\"spy\"}");

        TcpResponse response = handler.handleEvent(event, mock(TcpClientNotifier.class));

        assertEquals(500, response.getCode());
        verify(mrcpManage, never()).updateConnection(anyString(), any(), any(), any(), any());
    }
}
