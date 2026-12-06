"""Experimental residual-code student. No Android default or teacher replacement."""
import torch
from torch import nn
class TailMLP(nn.Module):
    def __init__(self, keep=4, width=256):
        super().__init__()
        assert 2<=keep<16
        self.keep=keep;self.width=width
        self.input_norm=nn.LayerNorm(3072)
        self.trunk=nn.Sequential(nn.Linear(3072,512),nn.SiLU(),nn.Linear(512,width),nn.SiLU())
        self.head=nn.Linear(width,(16-keep)*2048)
    def forward(self,talker_hidden,teacher_hidden,last_embedding):
        x=torch.cat((talker_hidden,teacher_hidden,last_embedding),dim=-1)
        return self.head(self.trunk(self.input_norm(x))).reshape(-1,16-self.keep,2048)

class SmallResidualGRU(nn.Module):
    """Conditional alternative; full autoregressive rollout must be evaluated."""
    def __init__(self,width=256):
        super().__init__();self.width=width
        self.initial=nn.Sequential(nn.LayerNorm(2048),nn.Linear(2048,width),nn.Tanh())
        self.embed_project=nn.Linear(1024,128);self.book=nn.Embedding(15,32)
        self.cell=nn.GRUCell(160,width)
        self.heads=nn.ModuleList(nn.Linear(width,2048) for _ in range(15))
    def forward(self,inputs):
        state=self.initial(inputs[:,:2].flatten(1))
        logits=[]
        for book in range(15):
            index=torch.full((len(inputs),),book,device=inputs.device,dtype=torch.long)
            x=torch.cat((self.embed_project(inputs[:,book+1]),self.book(index)),dim=-1)
            state=self.cell(x,state);logits.append(self.heads[book](state))
        return torch.stack(logits,1)

class TailGRU(nn.Module):
    """Keeps the original coarse books and models dependencies in the remaining books."""
    def __init__(self,keep=2,width=256):
        super().__init__();self.keep=keep;self.width=width
        self.initial=nn.Sequential(nn.LayerNorm(3072),nn.Linear(3072,width),nn.Tanh())
        self.embed_project=nn.Linear(1024,128);self.book=nn.Embedding(16-keep,32)
        self.cell=nn.GRUCell(160,width)
        self.heads=nn.ModuleList(nn.Linear(width,2048) for _ in range(16-keep))
    def init_state(self,talker_hidden,teacher_hidden,last_embedding):
        return self.initial(torch.cat((talker_hidden,teacher_hidden,last_embedding),-1))
    def step(self,state,embedding,relative_book):
        index=torch.full((len(state),),relative_book,device=state.device,dtype=torch.long)
        x=torch.cat((self.embed_project(embedding),self.book(index)),dim=-1)
        state=self.cell(x,state)
        return self.heads[relative_book](state),state
    def forward(self,inputs,teacher_hidden):
        state=self.init_state(inputs[:,0],teacher_hidden[:,self.keep-2],inputs[:,self.keep])
        logits=[]
        for book in range(16-self.keep):
            prediction,state=self.step(state,inputs[:,self.keep+book],book);logits.append(prediction)
        return torch.stack(logits,1)
